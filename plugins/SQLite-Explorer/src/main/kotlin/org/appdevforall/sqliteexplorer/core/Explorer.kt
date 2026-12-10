package org.appdevforall.sqliteexplorer.core

import org.json.JSONObject

/**
 * The database debugger of one app: Code on the Go's stored port and token for it. Equal when all four match, which
 * is how [EndpointChoice.choose] tells an endpoint that already failed from one the app has reported since.
 */
data class Endpoint(val applicationId: String, val port: Int, val token: String, val updatedAtMillis: Long) {
    // The token is the credential to the app's database: keep it out of logs and messages.
    override fun toString() = "Endpoint(applicationId=$applicationId, port=$port, token=<hidden>, updatedAtMillis=$updatedAtMillis)"
}

/** Which app to explore, given the open project's endpoints. */
object EndpointChoice {
    sealed class Outcome {
        /** No app of this project has reported a debugger: not built with it, or never run. */
        object NoneReported : Outcome()

        class One(val endpoint: Endpoint) : Outcome()

        /**
         * Every listed endpoint is one that already failed. Code on the Go never expires an endpoint, so a stopped
         * app stays listed with its old port and token until it reports again; connecting would fail the same way.
         */
        class Stale(val endpoints: List<Endpoint>) : Outcome()

        /** Several apps: the user picks. Most recently reported first. */
        class Several(val endpoints: List<Endpoint>) : Outcome()
    }

    /**
     * Called once the first request to [app] ([Connection.use] makes none, it only checks the token's format) has
     * succeeded, and only for the request that is still current: [remember]s [app] and forgets its failures. An app
     * the server refuses (a stale token, say) is never committed, or it would be picked again on every Connect,
     * leaving no way to the "Switch app" button. Run it on the main thread, from the load's success callback, so a
     * cancelled or superseded load cannot undo a newer failure mark.
     */
    fun commitVerified(app: String?, failed: FailedEndpoints, remember: (String) -> Unit) {
        if (app == null) return
        remember(app)
        failed.forgetApp(app)
    }

    /**
     * [failed] holds the endpoints that failed as unreachable or with a refused token. One equal to an entry (same
     * app, port, token and time) is left out of the choice, and if all are, the outcome is [Outcome.Stale]; an app
     * that reported again differs, so it is not stale.
     */
    fun choose(endpoints: List<Endpoint>, remembered: String?, failed: Set<Endpoint> = emptySet()): Outcome {
        if (endpoints.isEmpty()) return Outcome.NoneReported
        val live = endpoints.filter { it !in failed }
        if (live.isEmpty()) return Outcome.Stale(endpoints.sortedByDescending { it.updatedAtMillis })
        live.firstOrNull { it.applicationId == remembered }?.let { return Outcome.One(it) }
        if (live.size == 1) return Outcome.One(live[0])
        return Outcome.Several(live.sortedByDescending { it.updatedAtMillis })
    }
}

/**
 * The endpoints that failed as unreachable or with a refused token, for the screen's lifetime. Code on the Go keeps
 * listing a stopped app's old port and token, so [EndpointChoice.choose] skips an endpoint equal to one of these.
 * Written from a background thread too (a verified call), hence the concurrent set.
 */
class FailedEndpoints {
    private val set: MutableSet<Endpoint> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun mark(endpoint: Endpoint) {
        set += endpoint
    }

    /** A copy, for [EndpointChoice.choose]. */
    fun snapshot(): Set<Endpoint> = set.toSet()

    /** Forgets failures of endpoints that are no longer listed: the app reported again, or was removed. */
    fun retainListed(listed: List<Endpoint>) {
        set.retainAll(listed.toSet())
    }

    /** "Try again": the shown endpoints get one more attempt. */
    fun forget(endpoints: List<Endpoint>) {
        set.removeAll(endpoints.toSet())
    }

    /** The app answered, so whatever failed before for it is over. */
    fun forgetApp(applicationId: String) {
        set.removeAll { it.applicationId == applicationId }
    }

    /** How many of [listed] belong to another app than [applicationId] and have not failed. */
    fun countOthers(listed: List<Endpoint>, applicationId: String?): Int = listed.count { it !in set && it.applicationId != applicationId }

    /** How many of [listed] have not failed. */
    fun countUsable(listed: List<Endpoint>): Int = listed.count { it !in set }
}

/** The read-only tools of the app's database debugger, with their results parsed. Calls block. */
class Explorer(private val client: McpClient) {
    /** Runs [block], whose calls on this thread end when [token] is cancelled. */
    fun <T> using(token: CancelToken, block: () -> T): T = client.withToken(token, block)

    fun databases(): List<Database> = Database.parseList(client.callTool("list_databases"))

    fun schema(database: String): Schema = Schema.parse(client.callTool("get_schema", on(database)))

    /** One page of [table]'s rows, in the table's own order. */
    fun rows(database: String, table: String, offset: Long, pageSize: Int): QueryPage =
        query(database, Sql.selectAll(table), offset, pageSize)

    fun query(database: String, sql: String, offset: Long, pageSize: Int): QueryPage {
        require(pageSize in 1..MAX_PAGE_SIZE) { "Page size $pageSize is out of range." }
        val args = on(database).put("sql", sql).put("offset", offset).put("max_rows", pageSize)
        return QueryPage.parse(client.callTool("query", args))
    }

    fun plan(database: String, sql: String): QueryPlan = QueryPlan.parse(client.callTool("explain_query_plan", on(database).put("sql", sql)))

    fun stats(database: String): DatabaseStats = DatabaseStats.parse(client.callTool("get_stats", on(database)))

    /** `quick_check` unless [full], which runs `integrity_check` and can take much longer on a large database. */
    fun integrity(database: String, full: Boolean): IntegrityReport =
        IntegrityReport.parse(client.callTool("integrity_check", on(database).put("full", full)))

    private fun on(database: String) = JSONObject().put("database", database)

    companion object {
        /** The server's own limit on `max_rows`. */
        const val MAX_PAGE_SIZE = 1000
        const val DEFAULT_PAGE_SIZE = 100
    }
}

object Sql {
    /** A double-quoted SQLite identifier: inner quotes doubled, so any table name is safe in SQL. */
    fun quoteIdentifier(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

    fun selectAll(table: String): String = "SELECT * FROM ${quoteIdentifier(table)}"
}
