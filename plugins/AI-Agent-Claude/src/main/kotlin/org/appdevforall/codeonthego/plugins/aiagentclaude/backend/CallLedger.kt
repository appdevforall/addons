package org.appdevforall.codeonthego.plugins.aiagentclaude.backend

import org.appdevforall.codeonthego.plugins.aiagentclaude.errors.ClaudeHttpException
import kotlinx.coroutines.CancellationException
import org.json.JSONArray

/**
 * The assistant messages this backend reported calls from, kept as received and keyed by each
 * `tool_use` id, so the request after the calls can send the message back with `tool_result`
 * blocks that answer it (ADFA-7340). AI Core's history holds only text and ids: without this the
 * results went back as user text, and the model took its own result for the user's words.
 *
 * In memory only: a restored chat, a process death or another backend misses, and that group of
 * results falls back to text. Thread-safe.
 *
 * @param capacity the most ids kept; the oldest go first
 */
internal class CallLedger(private val capacity: Int = DEFAULT_CAPACITY) {

    private val byId = object : LinkedHashMap<String, JSONArray>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONArray>?) = size > capacity
    }

    /** Keeps [content] under each of its `tool_use` ids. */
    @Synchronized
    fun record(content: JSONArray) {
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            if (block.optString("type") == "tool_use") byId[block.optString("id")] = content
        }
    }

    /** The message that made the call [id], or null when this backend does not hold it. */
    @Synchronized
    fun content(id: String): JSONArray? = byId[id]

    companion object {
        /** Far more calls than one conversation's request carries. */
        const val DEFAULT_CAPACITY = 512

        private val PAIRING_WORDS = Regex("tool_use|tool_result|thinking")

        /**
         * Whether [e] is the API refusing what a paired request sends back: a call, a result or a
         * thinking block (one bound to a changed prefix, say). The text path sends none of these.
         */
        fun rejectsPairing(e: Throwable): Boolean =
            e is ClaudeHttpException && e.statusCode == 400 && PAIRING_WORDS.containsMatchIn(e.body)

        /**
         * Runs [attempt] with the ledger, and once more without it when the API refuses the pairing,
         * so a ledger bug or an API rule this missed costs one request rather than the turn.
         *
         * @param paired whether the request with the ledger paired any results; one that did not
         *   is the text request already, and is not sent twice
         * @param onFallback told before the retry, for the log
         * @param attempt sends the request, with the ledger when its argument is true
         */
        suspend fun <T> pairedOrText(
            paired: Boolean,
            onFallback: (Exception) -> Unit,
            attempt: suspend (useLedger: Boolean) -> T,
        ): T = try {
            attempt(paired)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!paired || !rejectsPairing(e)) throw e
            onFallback(e)
            attempt(false)
        }
    }
}
