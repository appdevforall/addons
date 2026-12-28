package org.appdevforall.codeonthego.plugins.aiagentmcp.settings

import android.content.SharedPreferences
import android.util.Log
import org.appdevforall.codeonthego.plugins.aiagentmcp.logging.LOG_PREFIX
import org.appdevforall.codeonthego.plugins.aiagentmcp.plugin.McpPlugin
import org.appdevforall.codeonthego.plugins.aiagentmcp.security.UnavailableSecretException
import org.appdevforall.codeonthego.plugins.aiagentmcp.security.UnreadableSecretException
import org.appdevforall.codeonthego.plugins.aiagentmcp.security.secureTokenStore
import org.appdevforall.codeonthego.plugins.aiagentmcp.transport.McpHeaders
import org.appdevforall.codeonthego.plugins.security.KeystoreSecretStore
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "$LOG_PREFIX.McpServerStore"

/**
 * The configured servers, their per-tool toggles and their tokens.
 *
 * One JSON blob under one preference key rather than a key per field: the list is small, always
 * read whole, and a partial write is what leaves a server with a URL and no toggles.
 */
object McpServerStore {

    /** Preferences file holding this plugin's settings. */
    const val PREFERENCE_FILE = "McpSettings"

    private const val KEY_SERVERS = "servers"
    private const val KEY_TOKEN_PREFIX = "token_"
    private const val KEY_HEADERS_PREFIX = "headers_"
    private const val KEY_ALLOW_DATABASE_WRITES = "allowDatabaseWrites"

    private const val FIELD_ID = "id"
    private const val FIELD_NAME = "name"
    private const val FIELD_URL = "url"
    private const val FIELD_ENABLED = "enabled"
    private const val FIELD_KNOWN_TOOLS = "knownTools"
    private const val FIELD_ENABLED_TOOLS = "enabledTools"

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /**
     * The server list as last read or written, with the preferences it belongs to.
     *
     * The check that a server is still configured (`McpServers.isConfigured`) runs under the health,
     * catalog and session locks, and a SQLite debugger entry's refresh waits on two of them while it
     * holds its own. Read from the preferences, that check parsed every server's JSON under them;
     * answered from here, it reads nothing and parses nothing.
     *
     * Every write puts the list it wrote here. A read puts what it read only by compare-and-set
     * against what it saw first, so a read that raced a write never puts the older list back. Kept
     * with the preferences it came from: a plugin initialized again reads its own afresh.
     */
    private class Snapshot(val prefs: SharedPreferences, val servers: List<McpServer>)

    private val snapshot = AtomicReference<Snapshot?>(null)

    /**
     * Serialises every read-modify-write of the server list.
     *
     * The list is one JSON blob, so each mutation reads it whole and puts it back whole: a refresh
     * on `McpPlugin`'s scope and a toggle on the screen's dispatcher interleave, and the loser's
     * write vanishes — the switch stays on while `enabledTools` on disk no longer holds it.
     */
    private val lock = Any()

    /**
     * Held while a server's URL, token or headers are written, and while a request reads its
     * credentials together with the URL they are for ([readTogether]). A reader then finds the URL
     * with the credentials saved with it, never the new URL with the old token or the old URL with
     * the new: a save writes the three one after another, and a request reading between two of
     * those writes paired one server's URL with another's credentials.
     *
     * Its own lock, not [lock] and not `McpConnections`': it is held across Keystore work, which
     * nothing waiting for the server list or the session map should sit behind. Taken before
     * [lock], never inside it. Nothing runs under it but this store's own reads and writes, the
     * Keystore's among them, never a listener.
     */
    private val credentialsLock = Any()

    /**
     * Runs [read] holding [credentialsLock]: what it reads of one server's URL, token and headers
     * was saved together. For a request's credentials, read with the URL they go to.
     */
    internal fun <T> readTogether(read: () -> T): T = synchronized(credentialsLock, read)

    /**
     * Registers [listener], called after any change to the servers or their toggles. Adding one
     * already registered does nothing, so a host that activates the plugin twice still gets one
     * call per change, and one [removeChangeListener] takes it out.
     */
    fun addChangeListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    /** Removes a listener added by [addChangeListener]. */
    fun removeChangeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /** How many change listeners are registered; a test seam for a listener registered twice. */
    internal val changeListenerCount: Int get() = listeners.size

    /**
     * Every configured server, in the order they were added.
     * @return the servers; empty before any is configured, or when the stored blob is unreadable.
     */
    fun servers(): List<McpServer> {
        val prefs = prefs() ?: return emptyList()
        val seen = snapshot.get()
        if (seen != null && seen.prefs === prefs) return seen.servers
        val read = parse(prefs.getString(KEY_SERVERS, null))
        snapshot.compareAndSet(seen, Snapshot(prefs, read))
        return read
    }

    /** The stored list in [raw], empty when there is none or it is unreadable. */
    private fun parse(raw: String?): List<McpServer> {
        if (raw == null) return emptyList()
        return try {
            fromJson(JSONArray(raw))
        } catch (e: Exception) {
            Log.e(TAG, "Stored server list is unreadable; treating it as empty", e)
            emptyList()
        }
    }

    private fun fromJson(array: JSONArray): List<McpServer> =
        (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(::toServer) }

    /**
     * Stores the two fields the add/edit dialog owns, leaving every other field as stored.
     *
     * The dialog holds a snapshot taken when it opened, while the tool switches write straight
     * through as they are tapped. Saving that snapshot whole is what silently reverted them, so
     * the merge happens here rather than in any caller that might forget it.
     *
     * @param server the candidate, carrying the id plus the edited name and URL.
     * @return the record as it now stands, for a caller holding a snapshot to refresh from.
     */
    fun saveDetails(server: McpServer): McpServer {
        val merged = synchronized(credentialsLock) { saveDetailsLocked(server) }
        fireChanged()
        return merged
    }

    /** [saveDetails] without telling the listeners. Call holding [credentialsLock]. */
    private fun saveDetailsLocked(server: McpServer): McpServer = synchronized(lock) {
        mergeDetails(servers().firstOrNull { it.id == server.id }, server).also(::upsertLocked)
    }

    /**
     * What [saveConnection] stored.
     * @property server the record as it now stands, for a caller holding a snapshot to refresh
     *   from.
     * @property tokenStored false when a token was given and could not be stored.
     * @property headersStored false when headers were given and could not be stored.
     */
    data class SavedConnection(
        val server: McpServer,
        val tokenStored: Boolean,
        val headersStored: Boolean,
    )

    /**
     * Stores what the add/edit dialog owns: the name and URL, as [saveDetails] does, and when given
     * the token and the headers. All in one step under [credentialsLock], so a request reading its
     * credentials ([readTogether]) finds the old URL with the old ones or the new URL with the new,
     * never one with the other. The listeners are told once, after.
     *
     * When the URL changes and a token or headers write fails, the old value is still stored, and
     * the new URL must not get it: it is forgotten in the same step. If forgetting it fails too,
     * the URL is put back instead, so the old credential stays with the URL it was entered for;
     * the returned record then carries the old URL. Either way the failure is reported in the
     * result, and the user enters the credential again.
     *
     * A null [token] or [headers] keeps the stored value, also when the URL changes: the new URL
     * is then sent that stored credential, on purpose. Pass blank or empty to forget it.
     *
     * Keystore work, so call this off the main thread.
     *
     * @param server the candidate, carrying the id plus the edited name and URL.
     * @param token the token to store, blank to forget it, or null to keep the stored one.
     * @param headers the headers to store, replacing the stored ones, empty to forget them, or null
     *   to keep them.
     * @return the record as it now stands, and which credentials could not be stored.
     */
    fun saveConnection(
        server: McpServer,
        token: String?,
        headers: Map<String, String>?,
    ): SavedConnection {
        val saved = synchronized(credentialsLock) {
            val before = server(server.id)
            var merged = saveDetailsLocked(server)
            val tokenStored = token?.let { writeToken(server.id, it) } ?: true
            val headersStored = headers?.let { writeHeaders(server.id, it) } ?: true
            if (before != null && before.url != merged.url && !(tokenStored && headersStored)) {
                // A write that failed left the old value stored, and the URL has moved: the new
                // URL must not get what was entered for the old one. Forget it, still under the
                // lock, so no request reads the pair between the writes.
                var forgotten = true
                if (!tokenStored) forgotten = writeToken(server.id, "") && forgotten
                if (!headersStored) forgotten = writeHeaders(server.id, emptyMap()) && forgotten
                if (!forgotten) {
                    // Forgetting failed too, so the old credential is still stored: put the URL
                    // back, which is the one it belongs to. The user's other edits are kept.
                    // Re-read the record: a toggle made during the Keystore writes lives only
                    // there, and restoring the older snapshot would undo it.
                    merged = synchronized(lock) {
                        val current = servers().firstOrNull { it.id == server.id }
                        if (current == null) merged
                        else current.copy(url = before.url).also(::upsertLocked)
                    }
                }
            }
            SavedConnection(merged, tokenStored, headersStored)
        }
        fireChanged()
        return saved
    }

    /**
     * Forgets a server's token and every extra header, in one step under [credentialsLock].
     *
     * Keystore work, so call this off the main thread.
     *
     * @param id the server.
     * @return true when neither is stored any more.
     */
    fun clearCredentials(id: String): Boolean {
        val cleared = synchronized(credentialsLock) {
            // Both, whatever the first returned: a token left behind is no reason to keep the
            // headers.
            val token = writeToken(id, "")
            val headers = writeHeaders(id, emptyMap())
            token && headers
        }
        fireChanged()
        return cleared
    }

    /**
     * Merges a dialog's edits onto the stored record.
     *
     * Pure and separate from the write, so the rule this screen kept getting wrong — everything but
     * the name and the URL comes from the store, never from the caller — is testable without a
     * device.
     *
     * @param stored the record as it stands, or null for a server being added.
     * @param edited the candidate the dialog built from its snapshot.
     * @return the record to write.
     */
    internal fun mergeDetails(stored: McpServer?, edited: McpServer): McpServer =
        stored?.copy(name = edited.name, url = edited.url) ?: edited

    /**
     * Switches a whole server on or off, by id, so a stale snapshot cannot carry its toggles back.
     * @param id the server.
     * @param enabled whether it may contribute tools.
     */
    fun setEnabled(id: String, enabled: Boolean) {
        synchronized(lock) {
            val server = servers().firstOrNull { it.id == id } ?: return
            upsertLocked(server.copy(enabled = enabled))
        }
        fireChanged()
    }

    /**
     * Whether the SQLite debugger entries offer their tools that change an app's database
     * (`ReadOnlyTrust.WRITE_TOOLS`, ADFA-7300). Off unless the user switched it on; every call of
     * such a tool still asks, and none is read-only, so "Always Allow" never covers one.
     *
     * Read under [lock], as [setAllowDatabaseWrites] stores it: a failed commit leaves its value in
     * SharedPreferences' memory until the rollback, and a read in between offered the write tools on
     * a switch that was never stored. Nothing run under [lock] waits for a lock that its holder may
     * hold while waiting for [lock], so a caller holding its own may read this. It waits for the
     * write in flight: a save of the switch holds [lock] for its commit, and for a rollback when the
     * commit fails.
     */
    fun allowDatabaseWrites(): Boolean = synchronized(lock) {
        prefs()?.getBoolean(KEY_ALLOW_DATABASE_WRITES, false) ?: false
    }

    /**
     * Switches [allowDatabaseWrites], then tells the listeners, so the Agent's tool list follows.
     *
     * @return false when the value could not be stored, and the switch is then unchanged. A failed
     *   commit still leaves the new value in SharedPreferences' memory, where it would hold until the
     *   app restarts and then turn back, so it is put back to the stored one.
     */
    fun setAllowDatabaseWrites(allow: Boolean): Boolean {
        val prefs = prefs() ?: return false
        // The read, the commit and the rollback are one step under [lock]: interleaved with another
        // thread's save, a failed one put back the value from before that save, undoing it.
        val stored = synchronized(lock) {
            val before = prefs.getBoolean(KEY_ALLOW_DATABASE_WRITES, false)
            if (prefs.edit().putBoolean(KEY_ALLOW_DATABASE_WRITES, allow).commit()) {
                true
            } else {
                Log.w(TAG, "Could not store the database-writes switch")
                prefs.edit().putBoolean(KEY_ALLOW_DATABASE_WRITES, before).commit()
                false
            }
        }
        // Outside the lock, as every listener call: a listener may read the store.
        if (stored) fireChanged()
        return stored
    }

    /**
     * The stored record for [id].
     * @param id the server.
     * @return the record, or null when it was never saved or has since been removed.
     */
    fun server(id: String): McpServer? = servers().firstOrNull { it.id == id }

    /**
     * Adds or replaces [server], matched by [McpServer.id]. Call holding [lock].
     *
     * Private on purpose: every field of the record is written, so a caller passing anything but a
     * record it just read back would revert whatever changed in between.
     *
     * @param server the server to store.
     */
    private fun upsertLocked(server: McpServer) {
        val current = servers().toMutableList()
        val index = current.indexOfFirst { it.id == server.id }
        if (index >= 0) current[index] = server else current += server
        writeLocked(current)
    }

    /**
     * Removes a server and forgets its token.
     * @param id the server to remove.
     */
    fun remove(id: String) {
        // The credentials lock too, like every write of a URL or a credential.
        synchronized(credentialsLock) {
            synchronized(lock) {
                prefs()?.edit()
                    ?.remove(KEY_TOKEN_PREFIX + id)
                    ?.remove(KEY_HEADERS_PREFIX + id)
                    ?.apply()
                writeLocked(servers().filterNot { it.id == id })
            }
        }
        fireChanged()
    }

    /**
     * Stores a server's bearer token, encrypted; blank forgets it. Call holding [credentialsLock],
     * through [saveConnection] or [clearCredentials], which tell the listeners: a new credential
     * has to reach the agent, or it keeps calling with the old one until something else happens to
     * touch the store.
     *
     * Internal for the tests, which have no Keystore to write to.
     *
     * @param id the server the token belongs to.
     * @param token the token, or blank to remove it.
     * @return true once it is on disk, or removed for a blank one; false when encrypting it or the
     *   write itself failed, which is what the pane must not report as saved.
     */
    internal fun writeToken(id: String, token: String): Boolean =
        secureTokenStore.write(prefs(), KEY_TOKEN_PREFIX + id, token)

    /**
     * Reads a server's bearer token.
     *
     * Keystore work, so call this off the main thread.
     *
     * @param id the server.
     * @return what is stored: nothing, the token, a token this device can no longer read, or one
     *   the keystore would not open just now.
     */
    fun token(id: String): KeystoreSecretStore.Stored =
        secureTokenStore.readAndMigrate(prefs(), KEY_TOKEN_PREFIX + id)

    /** True when a token is stored for [id], without decrypting it. */
    fun hasToken(id: String): Boolean = prefs()?.contains(KEY_TOKEN_PREFIX + id) == true

    /**
     * The extra headers configured for a server.
     *
     * Encrypted with the token, not stored beside the URL: a header is as often a credential as the
     * token is — an API key, a signed claim — and the store cannot tell which is which.
     *
     * Keystore work, so call this off the main thread.
     *
     * @param id the server.
     * @return the headers in the order they were entered; empty when there are none.
     */
    fun headers(id: String): Map<String, String> {
        val stored = secureTokenStore.readAndMigrate(prefs(), KEY_HEADERS_PREFIX + id)
        if (stored is KeystoreSecretStore.Stored.Unreadable) {
            // Same failure as an unreadable token, and reported the same way: sending the request
            // without them would look like the server refusing a credential that is still correct.
            throw UnreadableSecretException("The stored headers for '$id' cannot be decrypted.")
        }
        if (stored is KeystoreSecretStore.Stored.Unavailable) {
            // Kept apart from the above: these headers are very likely intact, so the caller is
            // told to retry instead of asking the user to enter them again.
            throw UnavailableSecretException("The stored headers for '$id' could not be read just now.")
        }
        val raw = (stored as? KeystoreSecretStore.Stored.Value)?.plain ?: return emptyMap()
        return try {
            val json = JSONObject(raw)
            val parsed = LinkedHashMap<String, String>()
            json.keys().forEach { name -> parsed[name] = json.optString(name) }
            McpHeaders.sanitize(parsed)
        } catch (e: Exception) {
            Log.e(TAG, "Stored headers for '$id' are unreadable; treating them as absent", e)
            emptyMap()
        }
    }

    /**
     * Stores a server's extra headers, encrypted; an empty map forgets them. Call holding
     * [credentialsLock], as for [writeToken].
     *
     * @param id the server the headers belong to.
     * @param headers the headers to store; unusable pairs are dropped.
     * @return true once they are on disk, or removed for an empty map; false when encrypting them
     *   or the write itself failed. Forgetting them on a store that was never opened is success:
     *   there is nothing on disk to remove.
     */
    internal fun writeHeaders(id: String, headers: Map<String, String>): Boolean {
        val clean = McpHeaders.sanitize(headers)
        val key = KEY_HEADERS_PREFIX + id
        // The empty map goes through write() as a blank, which removes the entry, rather than
        // through a bare remove/apply: the token's clear is synchronous and says whether it landed,
        // and headers left on disk for a credential the user just forgot are the same leak.
        val payload = if (clean.isEmpty()) {
            ""
        } else {
            val json = JSONObject()
            clean.forEach { (name, value) -> json.put(name, value) }
            json.toString()
        }
        // A clear with no preferences behind it has nothing to remove, so it succeeded; only a
        // write with something to store has genuinely failed.
        val prefs = prefs() ?: return clean.isEmpty()
        return secureTokenStore.write(prefs, key, payload)
    }

    /** Whether any extra header is configured for [id], without decrypting them. */
    fun hasHeaders(id: String): Boolean = prefs()?.contains(KEY_HEADERS_PREFIX + id) == true

    /**
     * Records the tools a server advertised, dropping toggles for tools it no longer has.
     * Does nothing when the server's URL is no longer the one the listing used: that list belongs
     * to the old endpoint, and applying it would drop the toggles of tools the new one may have.
     * @param id the server.
     * @param listedUrl the URL the tools were listed from.
     * @param toolNames the tools it just listed.
     */
    fun setKnownTools(id: String, listedUrl: String, toolNames: List<String>) {
        synchronized(lock) {
            val server = servers().firstOrNull { it.id == id } ?: return
            if (server.url != listedUrl) return
            val updated = server.copy(
                knownTools = toolNames,
                enabledTools = server.enabledTools.filterTo(mutableSetOf()) { it in toolNames },
            )
            // The health probe re-lists every server each cycle; an unchanged list must not make
            // the agent rebuild its whole tool set every minute.
            if (updated == server) return
            upsertLocked(updated)
        }
        fireChanged()
    }

    /**
     * Switches one tool on or off for a server.
     * @param id the server.
     * @param toolName the tool.
     * @param enabled whether the agent may see it.
     */
    fun setToolEnabled(id: String, toolName: String, enabled: Boolean) {
        synchronized(lock) {
            val server = servers().firstOrNull { it.id == id } ?: return
            val tools = server.enabledTools.toMutableSet()
            if (enabled) tools += toolName else tools -= toolName
            upsertLocked(server.copy(enabledTools = tools))
        }
        fireChanged()
    }

    /** A server with a fresh id, ready to be edited and stored. */
    fun newServer(name: String, url: String): McpServer =
        McpServer(id = UUID.randomUUID().toString(), name = name, url = url)

    /** Puts the whole list back. Call holding [lock]; the caller fires the listeners. */
    private fun writeLocked(servers: List<McpServer>) {
        val array = JSONArray()
        servers.forEach { array.put(toJson(it)) }
        val prefs = prefs() ?: return
        prefs.edit().putString(KEY_SERVERS, array.toString()).apply()
        // As a read would give it back, a blank name already filled in from the URL.
        snapshot.set(Snapshot(prefs, fromJson(array)))
    }

    private fun toJson(server: McpServer): JSONObject = JSONObject().apply {
        put(FIELD_ID, server.id)
        put(FIELD_NAME, server.name)
        put(FIELD_URL, server.url)
        put(FIELD_ENABLED, server.enabled)
        put(FIELD_KNOWN_TOOLS, JSONArray(server.knownTools))
        put(FIELD_ENABLED_TOOLS, JSONArray(server.enabledTools.toList()))
    }

    private fun toServer(json: JSONObject): McpServer? {
        val id = json.optString(FIELD_ID).takeIf { it.isNotBlank() } ?: return null
        return McpServer(
            id = id,
            name = json.optString(FIELD_NAME).ifBlank { json.optString(FIELD_URL) },
            url = json.optString(FIELD_URL),
            enabled = json.optBoolean(FIELD_ENABLED, true),
            knownTools = json.optJSONArray(FIELD_KNOWN_TOOLS).toStringList(),
            enabledTools = json.optJSONArray(FIELD_ENABLED_TOOLS).toStringList().toSet(),
        )
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optString(it).takeIf { name -> name.isNotBlank() } }
    }

    private fun prefs(): SharedPreferences? =
        McpPlugin.getContext()?.getPluginSharedPreferences(PREFERENCE_FILE)

    /**
     * Tells every listener, one failing listener costing only itself. A listener may call the
     * host, so a LinkageError is survived as well as an Exception; anything else, an
     * OutOfMemoryError above all, propagates to whoever made the change.
     */
    private fun fireChanged() {
        for (listener in listeners) {
            try {
                listener()
            } catch (e: Exception) {
                Log.e(TAG, "A settings change listener threw", e)
            } catch (e: LinkageError) {
                Log.e(TAG, "A settings change listener threw", e)
            }
        }
    }
}
