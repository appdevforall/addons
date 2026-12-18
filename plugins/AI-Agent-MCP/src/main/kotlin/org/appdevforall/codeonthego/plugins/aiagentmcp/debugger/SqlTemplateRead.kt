package org.appdevforall.codeonthego.plugins.aiagentmcp.debugger

import org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpCallResult
import org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpTool
import org.appdevforall.codeonthego.plugins.services.RoomSchema
import org.appdevforall.codeonthego.plugins.services.SqlTemplateException
import org.appdevforall.codeonthego.plugins.services.SqlTemplateFunction
import org.appdevforall.codeonthego.plugins.services.SqlTemplateService
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The SQLite debugger's `.read` with a Pebble template (ADFA-7302): a tool this plugin adds to each debugger entry whose
 * server has `get_template_variables`. It fetches the variables from the app, adds the project's Room schemas and
 * whether each database matches one, and has Code on the Go render the template ([SqlTemplateService]); the functions
 * a template calls are tool calls back to the same app. Nothing the SQL says is run: the model runs it with `query`
 * or `execute`, one statement at a time, until the user can manage transactions.
 *
 * @param templates the host's renderer.
 * @param callTool calls one of the entry's own tools, with its arguments.
 * @param timeoutMillis the render's time limit, functions included.
 * @param cancel stops the tool calls [callTool] makes, for a render that failed or timed out: the host stops waiting
 *   and interrupts its render thread, but a function blocked in a call to the app ignores the interrupt and would keep
 *   its request running after this read has returned.
 */
class SqlTemplateRead(
    private val templates: SqlTemplateService,
    private val callTool: (name: String, arguments: Map<String, Any?>) -> McpCallResult,
    private val timeoutMillis: Long = TIMEOUT_MILLIS,
    private val cancel: () -> Unit = {},
) {
    companion object {
        const val TOOL_NAME = "read_sql_template"

        /** The server tool this one needs; an older debugger has no such tool, and its entry gets no `.read`. */
        const val VARIABLES_TOOL = "get_template_variables"

        private const val QUERY_TOOL = "query"
        private const val INTEGRITY_TOOL = "integrity_check"
        private const val SUGGEST_INDEXES_TOOL = "suggest_indexes"
        private const val LINT_FOREIGN_KEYS_TOOL = "lint_foreign_keys"

        /**
         * The server tools the template's functions call, besides [VARIABLES_TOOL]. All read-only: a template reads, and
         * the model runs what it renders. `McpToolSource` lets a template reach these on an entry without user switches.
         */
        val FUNCTION_TOOLS: Set<String> = linkedSetOf(QUERY_TOOL, INTEGRITY_TOOL, SUGGEST_INDEXES_TOOL, LINT_FOREIGN_KEYS_TOOL)

        /** The whole render, functions included: more than one server call's 50 s, as a template may call several. */
        const val TIMEOUT_MILLIS = 110_000L

        /**
         * `distinct_values` and `sample_rows` defaults, and the most they return. `sample_rows` returns at most its
         * limit of rows, and `distinct_values` fails when the column has more distinct values than its limit; both fail
         * on a value the server cut. `distinct_values` asks for one row more than its limit to tell, and the server
         * returns at most [MAX_LIMIT] rows, so its own limit stops one lower, at [MAX_DISTINCT_LIMIT].
         */
        const val DEFAULT_LIMIT = 100L
        const val MAX_LIMIT = 1000L
        const val MAX_DISTINCT_LIMIT = MAX_LIMIT - 1

        /** Pebble's wording when a strict-variables template reads a `db` that is not set. */
        private const val MISSING_DB = "Root attribute [db] does not exist"

        val TOOL =
            McpTool(
                name = TOOL_NAME,
                description =
                    // AI Core keeps only the first 200 characters of a contributed description, and
                    // McpToolSource.describe puts "<applicationId> (SQLite debugger): " in front of it, so the
                    // sentences come in the order the model needs them; AppToolNamesTest holds them in that window.
                    "Renders a SQL template; nothing is run. -- not read, -- truncated: incomplete. " +
                        "Run via query or execute, one statement at a time, args. No template: lists. " +
                        "database: optional, default: the only one read. " +
                        "The result's first line, -- database: <path>, names the database it read; pass database " +
                        "(a database file path from list_databases, not the app or package) only when the app has " +
                        "several; the app's own SQL goes through query or execute, with user values as args. " +
                        "This is the sqlite3 shell's .read, with a Pebble template rendered by Code on the Go; the " +
                        "templates are the open project's *.sql.peb files. A template sees app, device, databases " +
                        "(each as $VARIABLES_TOOL returns it, plus schema_matches: true when the project's Room " +
                        "schema for its version has its identity hash, false when it differs, null when the project " +
                        "exports none for that version; and room_schema), db (the database named by database, or the " +
                        "only one read), room_schemas, project and render_time, and can call row_count(db, table), " +
                        "distinct_values(db, table, column, limit), sample_rows(db, table, n), integrity(db), " +
                        "suggest_indexes(db, sql) and lint_foreign_keys(db), and sees database_errors (a list of " +
                        "{database, error}, one per database not read) and truncated (true when a server list " +
                        "stopped at 20000 rows). When a database was not read, or a list was cut, the returned SQL " +
                        "starts with a comment line saying so (-- not read: <database>: <reason>, -- truncated: ...): " +
                        "do not take the result as complete. The read fails if the database named by database, or " +
                        "every database, could not be read. distinct_values fails when the column has more distinct " +
                        "values than limit (up to $MAX_DISTINCT_LIMIT); sample_rows returns at most limit rows (up to " +
                        "$MAX_LIMIT), not all of them. Both fail rather than return a value the server cuts (text " +
                        "over 4096 bytes, a BLOB over 1024), and sample_rows reads every column. Values are the " +
                        "server's JSON: an integer beyond 2^53 is a string, a BLOB is {hex, bytes, truncated}.",
                inputSchema =
                    mapOf(
                        "type" to "object",
                        "additionalProperties" to false,
                        "properties" to
                            mapOf(
                                "template" to
                                    mapOf(
                                        "type" to "string",
                                        "description" to "The template's path relative to the project root. Omit to list them.",
                                    ),
                                "database" to
                                    mapOf(
                                        "type" to "string",
                                        "description" to
                                            "Optional. Omit it to use the only database read; give a database file path from " +
                                            "list_databases only when the app has more than one. It is a database file path, " +
                                            "not the app or its package.",
                                    ),
                            ),
                        "required" to emptyList<String>(),
                    ),
                readOnlyHint = true,
            )

        /** [tools] with [TOOL] after them when the server offers [VARIABLES_TOOL] and nothing of that name already. */
        fun withTemplateTool(tools: List<McpTool>): List<McpTool> =
            if (tools.any { it.name == VARIABLES_TOOL } && tools.none { it.name == TOOL_NAME }) tools + TOOL else tools

        /**
         * Whether [schemas] has a schema for the database's [version] with its [identityHash]: true when one does, false
         * when the project has schemas of that version and none matches, null when it has none of that version (Room
         * writes them only with `exportSchema` on) or the database is not Room's.
         */
        fun schemaMatches(
            version: Long?,
            identityHash: String?,
            schemas: List<RoomSchema>,
        ): Boolean? {
            if (version == null || identityHash == null) return null
            val ofVersion = schemas.filter { it.version.toLong() == version }
            if (ofVersion.isEmpty()) return null
            return ofVersion.any { it.identityHash == identityHash }
        }

        fun quoteIdentifier(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

        /**
         * The failed result for [e], a failure of Code on the Go's own service (a missing permission, this plugin
         * disabled meanwhile): it says nothing of the app, so it is a result, never an exception.
         */
        fun hostFailed(e: Exception): McpCallResult {
            val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            val text =
                when (e) {
                    is SecurityException -> "Code on the Go did not allow it: $reason"
                    is java.util.concurrent.CancellationException -> "Code on the Go stopped the call, as this plugin was disabled or unloaded: $reason"
                    else -> "Code on the Go could not do it: $reason"
                }
            return McpCallResult(false, "", text)
        }
    }

    /** A failure of Code on the Go's own service, as opposed to one of the app: it says nothing of the app's health. */
    private class HostFailure(val what: String, cause: Exception) : Exception(cause.message ?: cause.javaClass.simpleName, cause)

    /** Runs a call to Code on the Go's service, naming what it was doing when it failed. */
    private inline fun <T> host(
        what: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            throw HostFailure(what, e)
        }

    /**
     * Runs the tool.
     *
     * @return the SQL, or the template list, as the tool's text; a failure says what went wrong, including
     *   one of Code on the Go's own service (a missing permission, a plugin disabled meanwhile), which is not
     *   an exception because it says nothing of the app.
     * @throws InterruptedException if the calling thread is interrupted while the host renders.
     * @throws Exception what a tool call to the app threw, such as an IOException when the app went
     *   away: the host would pass on only its message, so the caller could neither retry the call on
     *   the app's new address nor word the failure.
     */
    fun run(arguments: Map<String, Any?>): McpCallResult =
        try {
            runChecked(arguments)
        } catch (e: HostFailure) {
            val cause = e.cause as Exception
            val failure = hostFailed(cause)
            McpCallResult(false, "", "${e.what}: ${failure.errorMessage}")
        }

    private fun runChecked(arguments: Map<String, Any?>): McpCallResult {
        val template = (arguments["template"] as? String)?.takeIf { it.isNotBlank() }
        if (template == null) {
            val list = host("Listing the project's templates") { templates.listTemplates() }
            return McpCallResult(true, JSONObject().put("templates", JSONArray(list)).toString())
        }
        val database = (arguments["database"] as? String)?.takeIf { it.isNotBlank() }

        val fetched = callTool(VARIABLES_TOOL, if (database != null) mapOf("database" to database) else emptyMap())
        if (!fetched.success) return fetched
        val variables =
            try {
                plain(JSONObject(fetched.text)) as MutableMap<String, Any?>
            } catch (e: JSONException) {
                return McpCallResult(false, "", "$VARIABLES_TOOL answered something that is not JSON: ${e.message}")
            }

        val schemas = host("Reading the project's Room schemas") { templates.getRoomSchemas() }
        @Suppress("UNCHECKED_CAST")
        val databases = (variables["databases"] as? List<MutableMap<String, Any?>>).orEmpty()
        val errors = unread(variables["errors"])
        for (db in databases) {
            val room = db["room"] as? Map<*, *>
            val version = (room?.get("schema_version") as? Number)?.toLong()
            val hash = room?.get("identity_hash") as? String
            db["schema_matches"] = schemaMatches(version, hash, schemas)
            db["room_schema"] = schemas.firstOrNull { it.version.toLong() == version && it.identityHash == hash }
        }
        // A named database is never swapped for another: the server reads a given database under the very path it was
        // given (it refuses a path it does not know), so an entry with another path is not the one asked for, and the
        // read would render against it under "(given)". The failure below then names why the given one was not read.
        val selected =
            if (database != null) {
                databases.firstOrNull { it["path"] == database }
            } else {
                databases.singleOrNull()
            }
        if (database != null && selected == null) {
            // Only the named database's own entry: another database's reason is not why this one was not read.
            val why = errors.firstOrNull { it.first == database }?.second
            return McpCallResult(
                false,
                "",
                if (why != null) "$database was not read: ${oneLine(why)}" else "Unknown database $database: list_databases gives the names.",
            )
        }
        if (database == null && databases.isEmpty() && errors.isNotEmpty()) {
            // Nothing was read, so db would not exist and the template would fail on that, not on why.
            val why = errors.joinToString("; ") { (name, reason) -> "$name: ${oneLine(reason)}" }
            return McpCallResult(false, "", "No database was read: $why")
        }
        val truncated = variables["truncated"] == true
        val all = LinkedHashMap<String, Any?>()
        all["app"] = variables["app"]
        all["device"] = variables["device"]
        all["databases"] = databases
        if (selected != null) all["db"] = selected
        all["room_schemas"] = schemas
        // Kept out of databases above: a template cannot tell a database that failed from one it did not ask for.
        all["database_errors"] = variables["errors"] ?: emptyList<Any?>()
        all["truncated"] = truncated

        // One comment line per gap, ahead of the SQL: a result that left a database out must not look complete.
        val header = StringBuilder()
        // First, so the model sees which database was read and that the default was fine: it re-called with a wrong
        // database after a success when nothing said so. With two or more databases and none given, db is not set.
        if (selected != null) {
            val path = oneLine(selected["path"]?.toString() ?: selected["name"]?.toString() ?: "?")
            // With no database given, the one read is the app's only database only if nothing else went unread.
            val how =
                when {
                    database != null -> " (given)"
                    errors.isEmpty() -> " (the app's only database)"
                    else -> " (the only database read)"
                }
            header.append("-- database: ").append(path).append(how).append('\n')
        }
        for ((name, why) in errors) header.append("-- not read: ").append(oneLine(name)).append(": ").append(oneLine(why)).append('\n')
        if (truncated) {
            header.append("-- truncated: a list in the database variables stopped at the server's limit of 20000 rows\n")
        }

        val callFailure = CallFailure()
        return try {
            val sql =
                try {
                    templates.render(template, all, functions(callFailure), timeoutMillis)
                } catch (e: Exception) {
                    // On a timeout the host gives up on its render thread, where a function may still be blocked in a
                    // call to the app: SqlTemplateRenderer interrupts it, which a socket read ignores. Cancelling ends
                    // that request. Not when a call to the app threw: that ended the render, nothing is left running,
                    // and the exception is rethrown for the retry, which a cancelled call would refuse.
                    // Stopped first: the cancelled call then fails on the render thread, and that failure is the
                    // cancel's doing, not the app's, so it must not be rethrown in place of this one.
                    if (callFailure.stop() == null) cancel()
                    throw e
                }
            McpCallResult(true, header.toString() + sql)
        } catch (e: SqlTemplateException) {
            missingDb(e, callFailure, database, databases) ?: failed(e, callFailure)
        } catch (e: IllegalArgumentException) {
            failed(e, callFailure)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            // The service's own failures too (IllegalStateException, SecurityException, CancellationException):
            // told apart from the app's, which failed() rethrows.
            callFailure.thrown()?.let { throw it }
            hostFailed(e)
        }
    }

    /** The server's `errors` as (database, reason) pairs; a malformed entry still names itself. */
    private fun unread(errors: Any?): List<Pair<String, String>> =
        (errors as? List<*>).orEmpty().map {
            val entry = it as? Map<*, *>
            (entry?.get("database") as? String ?: "?") to (entry?.get("error") as? String ?: it.toString())
        }

    private fun oneLine(text: String) = text.replace(Regex("\\s*[\\r\\n]+\\s*"), " ")

    /**
     * What the template's functions did wrong, for [failed]: the first exception a tool call threw, which [run]
     * rethrows, and the first failed result's message, which the host's own message must carry.
     *
     * Written on the host's render thread and read on the caller's, so every access holds this object's lock. [stop]
     * freezes both once the render has failed: a call still running then (one the read cancels) fails afterwards
     * because of the cancel, and what it throws must not replace why the render failed.
     */
    private class CallFailure {
        private var stopped = false
        private var thrown: Exception? = null
        private var message: String? = null

        /** Keeps [e] unless an exception was kept already or [stop] was called. */
        @Synchronized
        fun recordThrown(e: Exception) {
            if (!stopped && thrown == null) thrown = e
        }

        /** Keeps [why] unless a message was kept already or [stop] was called. */
        @Synchronized
        fun recordMessage(why: String) {
            if (!stopped && message == null) message = why
        }

        /** Freezes what was recorded, ignoring every later record. @return the exception kept before. */
        @Synchronized
        fun stop(): Exception? {
            stopped = true
            return thrown
        }

        @Synchronized
        fun thrown(): Exception? = thrown

        @Synchronized
        fun message(): String? = message
    }

    /**
     * The failure for a template that read `db` when none is set: [database] was not given and two or more databases
     * were read. Null for any other failure, which keeps its own message. Matched on Pebble's strict-variables message,
     * which SqlTemplateService passes on as it is: "Root attribute [db] does not exist or can not be accessed ...".
     */
    private fun missingDb(
        e: Exception,
        callFailure: CallFailure,
        database: String?,
        databases: List<Map<String, Any?>>,
    ): McpCallResult? {
        if (database != null || databases.size < 2) return null
        if (callFailure.thrown() != null || callFailure.message() != null) return null
        if (e.message?.contains(MISSING_DB) != true) return null
        val names = databases.joinToString(", ") { oneLine(it["path"]?.toString() ?: it["name"]?.toString() ?: "?") }
        return McpCallResult(
            false,
            "",
            "db is set only when database is given or only one database was read; these were read: $names. " +
                "Call again with database set to one of them.",
        )
    }

    private fun failed(
        e: Exception,
        callFailure: CallFailure,
    ): McpCallResult {
        callFailure.thrown()?.let { throw it }
        val hosts = e.message
        val server = callFailure.message()
        // The host's message says where in the template; the server's says what went wrong. Both reach the caller.
        val text =
            when {
                server == null -> hosts ?: "The template could not be rendered."
                hosts == null -> server
                hosts.contains(server) -> hosts
                else -> "$hosts: $server"
            }
        return McpCallResult(false, "", text)
    }

    /**
     * The template's functions: each one tool call to the app, made only when the template calls it.
     *
     * @param callFailure gets the first exception a tool call throws, for [run] to rethrow, and the first failed result's message.
     */
    private fun functions(callFailure: CallFailure): Map<String, SqlTemplateFunction> =
        mapOf(
            "row_count" to
                SqlTemplateFunction { args ->
                    // count(*), not count(1): only count(*) gets SQLite's OP_Count fast path.
                    val result = query(callFailure, path(args, 0), "SELECT count(*) FROM ${table(args, 1)}", emptyList())
                    firstCell(result)
                },
            "distinct_values" to
                SqlTemplateFunction { args ->
                    val column = quoteIdentifier(column(args, 2))
                    val limit = limit(args, 3, MAX_DISTINCT_LIMIT)
                    // One row more than the limit, to tell a column that has exactly [limit] values from one with more.
                    val result =
                        queryUpTo(
                            callFailure,
                            path(args, 0),
                            "SELECT DISTINCT $column FROM ${table(args, 1)} ORDER BY 1 LIMIT ?",
                            limit + 1,
                        )
                    // The limit comes first: a cut value in the extra row is not why this fails, and a higher limit is the fix.
                    if (rows(result).size > limit) {
                        throw IllegalStateException(
                            "more than $limit distinct values; " +
                                if (limit < MAX_DISTINCT_LIMIT) {
                                    "raise the limit up to $MAX_DISTINCT_LIMIT or narrow the query"
                                } else {
                                    "narrow the query (the limit is already its most, $MAX_DISTINCT_LIMIT)"
                                },
                        )
                    }
                    whole(result).map { it.firstOrNull() }
                },
            "sample_rows" to
                SqlTemplateFunction { args ->
                    val result = queryUpTo(callFailure, path(args, 0), "SELECT * FROM ${table(args, 1)} LIMIT ?", limit(args, 2, MAX_LIMIT))
                    @Suppress("UNCHECKED_CAST")
                    val columns = (result["columns"] as? List<String>).orEmpty()
                    whole(result).map { row -> columns.indices.associate { columns[it] to row.getOrNull(it) } }
                },
            "integrity" to SqlTemplateFunction { args -> tool(callFailure, INTEGRITY_TOOL, mapOf("database" to path(args, 0))) },
            "suggest_indexes" to
                SqlTemplateFunction { args ->
                    tool(callFailure, SUGGEST_INDEXES_TOOL, mapOf("database" to path(args, 0), "sql" to string(args, 1, "sql")))
                },
            "lint_foreign_keys" to SqlTemplateFunction { args -> tool(callFailure, LINT_FOREIGN_KEYS_TOOL, mapOf("database" to path(args, 0))) },
        )

    private fun query(
        callFailure: CallFailure,
        database: String,
        sql: String,
        args: List<Any?>,
    ): Map<String, Any?> = tool(callFailure, QUERY_TOOL, mapOf("database" to database, "sql" to sql, "args" to JSONArray(args)))

    /**
     * Runs [sql], whose one parameter is [limit], asking the server for that many rows: its own default is
     * 100, whatever LIMIT the SQL has.
     */
    private fun queryUpTo(
        callFailure: CallFailure,
        database: String,
        sql: String,
        limit: Long,
    ): Map<String, Any?> =
        tool(callFailure, QUERY_TOOL, mapOf("database" to database, "sql" to sql, "args" to JSONArray(listOf(limit)), "max_rows" to limit))

    /**
     * [result]'s rows, which must be all of them and whole: a template that builds an IN list or a CASE from
     * them would otherwise be silently incomplete or splice a cut value.
     */
    private fun whole(result: Map<String, Any?>): List<List<Any?>> {
        val rows = rows(result)
        if (result["has_more"] == true) {
            throw IllegalStateException("the server returned only ${rows.size} rows: the rest did not fit in one result; ask for fewer")
        }
        val cut = (result["truncated_cells"] as? Number)?.toLong() ?: 0L
        if (cut > 0) throw IllegalStateException("the server cut $cut values to the length it returns, so they cannot be used whole")
        return rows
    }

    /**
     * Calls [name] and returns its structured result; a failed result stops the render with the server's message.
     * An exception from the call itself is kept in [callFailure] as well.
     */
    @Suppress("UNCHECKED_CAST")
    private fun tool(
        callFailure: CallFailure,
        name: String,
        arguments: Map<String, Any?>,
    ): Map<String, Any?> {
        val result =
            try {
                callTool(name, arguments)
            } catch (e: Exception) {
                callFailure.recordThrown(e)
                throw e
            }
        if (!result.success) {
            val why = result.errorMessage ?: "$name failed"
            callFailure.recordMessage(why)
            throw IllegalStateException(why)
        }
        return plain(JSONObject(result.text)) as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun rows(result: Map<String, Any?>): List<List<Any?>> = (result["rows"] as? List<List<Any?>>).orEmpty()

    private fun firstCell(result: Map<String, Any?>): Any? = rows(result).firstOrNull()?.firstOrNull()

    /** A database argument: its path, or a database map from the variables (its `path`). */
    private fun path(
        args: List<Any?>,
        index: Int,
    ): String =
        when (val v = args.getOrNull(index)) {
            is String -> v
            is Map<*, *> -> v["path"] as? String ?: throw IllegalArgumentException("argument ${index + 1} has no path")
            else -> throw IllegalArgumentException("argument ${index + 1} must be a database or its path")
        }

    private fun table(
        args: List<Any?>,
        index: Int,
    ): String =
        when (val v = args.getOrNull(index)) {
            is String -> quoteIdentifier(v)
            is Map<*, *> -> quoteIdentifier(v["name"] as? String ?: throw IllegalArgumentException("argument ${index + 1} has no name"))
            else -> throw IllegalArgumentException("argument ${index + 1} must be a table or its name")
        }

    private fun string(
        args: List<Any?>,
        index: Int,
        what: String,
    ): String = args.getOrNull(index) as? String ?: throw IllegalArgumentException("argument ${index + 1} ($what) must be a string")

    /** A distinct_values column: its name, or a column map from the variables (its `name`). */
    private fun column(
        args: List<Any?>,
        index: Int,
    ): String =
        when (val v = args.getOrNull(index)) {
            is String -> v
            is Map<*, *> -> v["name"] as? String ?: throw IllegalArgumentException("argument ${index + 1} has no name")
            else -> throw IllegalArgumentException("argument ${index + 1} (column) must be a column or its name")
        }

    /** An absent or null limit is [DEFAULT_LIMIT]; anything but a whole number from 1 to [max] fails. */
    private fun limit(
        args: List<Any?>,
        index: Int,
        max: Long,
    ): Long {
        val v = args.getOrNull(index) ?: return DEFAULT_LIMIT
        val what = "argument ${index + 1} (limit) must be a whole number from 1 to $max"
        val n = v as? Number ?: throw IllegalArgumentException(what)
        val d = n.toDouble()
        require(!d.isNaN() && !d.isInfinite() && d == Math.floor(d)) { what }
        val long = n.toLong()
        require(long in 1..max) { what }
        return long
    }

    /** JSON as plain Kotlin values, mutable so database maps can take the derived keys. A JSON integer stays a Long. */
    private fun plain(value: Any?): Any? =
        when (value) {
            null, JSONObject.NULL -> null
            is JSONObject -> LinkedHashMap<String, Any?>().apply { for (k in value.keys()) put(k, plain(value.get(k))) }
            is JSONArray -> MutableList(value.length()) { plain(value.get(it)) }
            is Int -> value.toLong()
            is java.math.BigDecimal -> value.toDouble()
            is java.math.BigInteger -> value.toLong()
            else -> value
        }
}
