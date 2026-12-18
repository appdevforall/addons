package org.appdevforall.codeonthego.plugins.aiagentmcp.debugger

import org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpCallResult
import org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpTool
import org.appdevforall.codeonthego.plugins.services.RoomSchema
import org.appdevforall.codeonthego.plugins.services.SqlTemplateException
import org.appdevforall.codeonthego.plugins.services.SqlTemplateFunction
import org.appdevforall.codeonthego.plugins.services.SqlTemplateService
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException

/** `.read` with a Pebble template (ADFA-7302): what the render is given, and what each function asks the app. */
class SqlTemplateReadTest {
    private fun schema(version: Int, hash: String) =
        RoomSchema("com.example.AppDatabase", version, hash, "app/schemas/com.example.AppDatabase/$version.json", emptyList(), emptyList())

    /** A host that records the render's input and runs [script] in place of a template. */
    private class FakeHost(
        val schemas: List<RoomSchema> = emptyList(),
        /** Thrown by the matching call as Code on the Go's own service would, not wrapped as a template failure. */
        val listFails: Exception? = null,
        val schemasFail: Exception? = null,
        val renderFails: Exception? = null,
        /** How a function's failure is worded by the host: it keeps the function's message when null. */
        val wrap: ((String, Exception) -> String)? = null,
        val script: (Map<String, *>, Map<String, SqlTemplateFunction>) -> String = { _, _ -> "SELECT 1" },
    ) : SqlTemplateService {
        var variables: Map<String, *>? = null
        var template: String? = null

        override fun getRoomSchemas(): List<RoomSchema> = schemasFail?.let { throw it } ?: schemas

        override fun listTemplates(): List<String> = listFails?.let { throw it } ?: listOf("sqlite/a.sql.peb")

        override fun render(
            templatePath: String,
            variables: Map<String, *>,
            functions: Map<String, SqlTemplateFunction>,
            timeoutMillis: Long,
        ): String {
            template = templatePath
            this.variables = variables
            renderFails?.let { throw it }
            return try {
                script(variables, functions)
            } catch (e: Exception) {
                throw SqlTemplateException(wrap?.invoke(templatePath, e) ?: "$templatePath: ${e.message}", e)
            }
        }
    }

    private companion object {
        const val ONLY_HEADER = "-- database: /data/app.db (the app's only database)\n"
    }

    private val calls = mutableListOf<Pair<String, Map<String, Any?>>>()

    private fun variablesJson(
        identityHash: String? = "h2",
        errors: JSONArray = JSONArray(),
        truncated: Boolean = false,
    ) = JSONObject()
            .put("app", JSONObject().put("package", "com.example"))
            .put("device", JSONObject().put("api_level", 34))
            .put(
                "databases",
                JSONArray().put(
                    JSONObject()
                        .put("path", "/data/app.db")
                        .put("name", "app.db")
                        .put(
                            "room",
                            if (identityHash == null) {
                                JSONObject.NULL
                            } else {
                                JSONObject().put("schema_version", 2).put("identity_hash", identityHash)
                            },
                        ),
                ),
            ).put("errors", errors)
        .put("truncated", truncated)

    private fun app(
        identityHash: String? = "h2",
        answers: Map<String, JSONObject> = emptyMap(),
        variables: JSONObject = variablesJson(identityHash),
    ): (String, Map<String, Any?>) -> McpCallResult = { name, args ->
        calls += name to args
        when (name) {
            SqlTemplateRead.VARIABLES_TOOL -> McpCallResult(true, variables.toString())
            else -> answers[name]?.let { McpCallResult(true, it.toString()) } ?: McpCallResult(false, "", "no such table: nope")
        }
    }

    @Test fun schemaMatchesIsTrueFalseOrUnknown() {
        val schemas = listOf(schema(1, "h1"), schema(2, "h2"))
        assertEquals(true, SqlTemplateRead.schemaMatches(2, "h2", schemas))
        assertEquals(false, SqlTemplateRead.schemaMatches(2, "other", schemas))
        assertNull("no schema exported for that version", SqlTemplateRead.schemaMatches(3, "h3", schemas))
        assertNull("not a Room database", SqlTemplateRead.schemaMatches(null, null, schemas))
    }

    @Test fun theRenderGetsTheAppsVariablesWithSchemaMatchesAndTheSelectedDatabase() {
        val host = FakeHost(schemas = listOf(schema(2, "h2")))
        val result = SqlTemplateRead(host, app()).run(mapOf("template" to "sqlite/a.sql.peb"))
        assertTrue(result.errorMessage, result.success)
        assertEquals(ONLY_HEADER + "SELECT 1", result.text)
        val vars = host.variables!!
        assertEquals("com.example", (vars["app"] as Map<*, *>)["package"])
        val db = vars["db"] as Map<*, *>
        assertEquals("/data/app.db", db["path"])
        assertEquals(true, db["schema_matches"])
        assertEquals(schema(2, "h2"), db["room_schema"])
        assertEquals(listOf(schema(2, "h2")), vars["room_schemas"])
        // Only the variables were fetched: no function was called.
        assertEquals(listOf(SqlTemplateRead.VARIABLES_TOOL), calls.map { it.first })
    }

    @Test fun aDatabaseWhoseHashDiffersDoesNotMatch() {
        val host = FakeHost(schemas = listOf(schema(2, "h2")))
        SqlTemplateRead(host, app(identityHash = "changed")).run(mapOf("template" to "t.sql.peb"))
        val db = host.variables!!["db"] as Map<*, *>
        assertEquals(false, db["schema_matches"])
        assertNull(db["room_schema"])
    }

    @Test fun functionsAreToolCallsMadeOnlyWhenCalled() {
        val countResult = JSONObject().put("columns", JSONArray().put("count(*)")).put("rows", JSONArray().put(JSONArray().put(42)))
        val sample =
            JSONObject()
                .put("columns", JSONArray().put("id").put("name"))
                .put("rows", JSONArray().put(JSONArray().put(1).put("a")))
        var answers = mapOf("query" to countResult)
        val host =
            FakeHost { _, functions ->
                val n = functions.getValue("row_count").call(listOf(mapOf("path" to "/data/app.db"), "we\"ird"))
                "SELECT $n"
            }
        val result = SqlTemplateRead(host, { n, a -> app(answers = answers)(n, a) }).run(mapOf("template" to "t.sql.peb"))
        assertEquals(ONLY_HEADER + "SELECT 42", result.text)
        val (name, args) = calls.last()
        assertEquals("query", name)
        assertEquals("/data/app.db", args["database"])
        // count(*), for SQLite's fast path, and the table name quoted
        assertEquals("SELECT count(*) FROM \"we\"\"ird\"", args["sql"])

        answers = mapOf("query" to sample)
        calls.clear()
        val rowsHost =
            FakeHost { _, functions ->
                val rows = functions.getValue("sample_rows").call(listOf("/data/app.db", "t", 5L)) as List<*>
                (rows.single() as Map<*, *>).entries.joinToString { "${it.key}=${it.value}" }
            }
        assertEquals(ONLY_HEADER + "id=1, name=a", SqlTemplateRead(rowsHost, { n, a -> app(answers = answers)(n, a) }).run(mapOf("template" to "t.sql.peb")).text)
        assertEquals("SELECT * FROM \"t\" LIMIT ?", calls.last().second["sql"])
        assertEquals("[5]", calls.last().second["args"].toString())
    }

    @Test fun aFailingFunctionFailsTheReadWithTheServersMessage() {
        // A host that words a failed function by its own text alone: the server's message must still reach the caller.
        val host =
            FakeHost(wrap = { path, _ -> "$path: a function failed" }) { _, functions ->
                functions.getValue("integrity").call(listOf("/data/app.db")).toString()
            }
        val result = SqlTemplateRead(host, app()).run(mapOf("template" to "t.sql.peb"))
        assertFalse(result.success)
        assertEquals("t.sql.peb: a function failed: no such table: nope", result.errorMessage)
        // A host that keeps the message is not repeated.
        val keeping = FakeHost { _, functions -> functions.getValue("integrity").call(listOf("/data/app.db")).toString() }
        assertEquals("t.sql.peb: no such table: nope", SqlTemplateRead(keeping, app()).run(mapOf("template" to "t.sql.peb")).errorMessage)
    }

    private fun queryAnswer(
        rows: Int,
        hasMore: Boolean = false,
        truncatedCells: Int = 0,
    ) = JSONObject()
        .put("columns", JSONArray().put("v"))
        .put("rows", JSONArray().apply { repeat(rows) { put(JSONArray().put(it)) } })
        .put("has_more", hasMore)
        .put("truncated_cells", truncatedCells)

    @Test fun distinctValuesAndSampleRowsAskTheServerForTheirWholeLimit() {
        val host =
            FakeHost { _, functions ->
                functions.getValue("distinct_values").call(listOf("/data/app.db", "t", "c", 500L))
                functions.getValue("sample_rows").call(listOf("/data/app.db", "t", 700L))
                functions.getValue("sample_rows").call(listOf("/data/app.db", "t"))
                "SELECT 1"
            }
        val result = SqlTemplateRead(host, app(answers = mapOf("query" to queryAnswer(3)))).run(mapOf("template" to "t.sql.peb"))
        assertTrue(result.errorMessage, result.success)
        // Without max_rows the server returns its default of 100 rows, whatever LIMIT the SQL has.
        val maxRows = calls.filter { it.first == "query" }.map { it.second["max_rows"] }
        // distinct_values asks for one more than its limit, to tell a column with exactly that many values from one with more.
        assertEquals(listOf(501L, 700L, SqlTemplateRead.DEFAULT_LIMIT), maxRows)
        assertEquals("[501]", calls.first { it.first == "query" }.second["args"].toString())
    }

    @Test fun aResultTheServerCutFailsTheFunctionInsteadOfReachingTheTemplate() {
        val cut = listOf(queryAnswer(2, hasMore = true) to "did not fit", queryAnswer(2, truncatedCells = 1) to "cut")
        val uses = listOf("distinct_values" to listOf<Any?>("/data/app.db", "t", "c", 10L), "sample_rows" to listOf<Any?>("/data/app.db", "t", 10L))
        for ((answer, words) in cut) {
            for ((fn, args) in uses) {
                val host = FakeHost { _, functions -> functions.getValue(fn).call(args).toString() }
                val result = SqlTemplateRead(host, app(answers = mapOf("query" to answer))).run(mapOf("template" to "t.sql.peb"))
                assertFalse("$fn with $answer", result.success)
                assertTrue(result.errorMessage, result.errorMessage!!.contains(words))
            }
        }
    }

    // The variables call's failures already reach the caller as exceptions, which EndpointRetry retries on the
    // app's new address and McpErrorFormatter words; a function's must too, not arrive as the host's message.
    @Test fun aFunctionsFailedCallReachesTheCallerAsItsOwnException() {
        val host = FakeHost { _, functions -> functions.getValue("row_count").call(listOf("/data/app.db", "t")).toString() }
        val lost = ConnectException("Connection refused")
        val callTool: (String, Map<String, Any?>) -> McpCallResult = { name, args ->
            if (name == "query") throw lost else app()(name, args)
        }
        val thrown = assertThrows(ConnectException::class.java) { SqlTemplateRead(host, callTool).run(mapOf("template" to "t.sql.peb")) }
        assertSame(lost, thrown)
    }

    @Test fun withoutATemplateItListsThem() {
        val result = SqlTemplateRead(FakeHost(), app()).run(emptyMap())
        assertEquals("""{"templates":["sqlite/a.sql.peb"]}""", result.text)
        assertTrue(calls.isEmpty())
    }

    @Test fun theToolIsAddedOnlyForAServerWithTemplateVariables() {
        val old = listOf(McpTool("query", "q", readOnlyHint = true))
        assertEquals(old, SqlTemplateRead.withTemplateTool(old))
        val current = old + McpTool(SqlTemplateRead.VARIABLES_TOOL, "v", readOnlyHint = true)
        assertEquals(current + SqlTemplateRead.TOOL, SqlTemplateRead.withTemplateTool(current))
        assertTrue(ReadOnlyTrust.isReadOnly(SqlTemplateRead.TOOL))
        assertTrue(SqlTemplateRead.TOOL_NAME in ReadOnlyTrust.enabledTools(SqlTemplateRead.withTemplateTool(current)))
    }

    private fun two(
        errors: JSONArray = JSONArray(),
        truncated: Boolean = false,
        only: String? = null,
    ): JSONObject {
        val base = variablesJson(errors = errors, truncated = truncated)
        val dbs = JSONArray()
        for (name in listOf("/data/a.db", "/data/b.db")) {
            if (only == null || only == name) dbs.put(JSONObject().put("path", name).put("name", name.substringAfterLast('/')).put("room", JSONObject.NULL))
        }
        return base.put("databases", dbs)
    }

    private fun read(
        host: FakeHost,
        variables: JSONObject = variablesJson(),
        arguments: Map<String, Any?> = emptyMap(),
        answers: Map<String, JSONObject> = emptyMap(),
    ) = SqlTemplateRead(host, app(variables = variables, answers = answers)).run(mapOf("template" to "t.sql.peb") + arguments)

    private fun call(
        fn: String,
        vararg args: Any?,
        answers: Map<String, JSONObject> = mapOf("query" to queryAnswer(3)),
    ): McpCallResult {
        val host = FakeHost { _, functions -> functions.getValue(fn).call(args.toList()).toString() }
        return read(host, answers = answers)
    }

    @Test fun theDatabaseArgumentGoesToTheServerAndSelectsDb() {
        val host = FakeHost { vars, _ -> ((vars["db"] as Map<*, *>)["path"]).toString() }
        val result = read(host, two(only = "/data/b.db"), mapOf("database" to "/data/b.db"))
        assertEquals("-- database: /data/b.db (given)\n/data/b.db", result.text)
        assertEquals(mapOf("database" to "/data/b.db"), calls.single().second)
        // Two databases and none named: there is no db.
        assertFalse(read(host, two()).success)
        assertNull(host.variables!!["db"])
    }

    @Test fun aNamedDatabaseThatWasNotReadFailsTheReadWithTheServersReason() {
        val errors = JSONArray().put(JSONObject().put("database", "/data/b.db").put("error", "database disk image is malformed"))
        val result = read(FakeHost(), two(errors = errors, only = "/data/a.db").put("databases", JSONArray()), mapOf("database" to "/data/b.db"))
        assertFalse(result.success)
        assertEquals("/data/b.db was not read: database disk image is malformed", result.errorMessage)
        val none = read(FakeHost(), variablesJson().put("databases", JSONArray()), mapOf("database" to "/data/c.db"))
        assertFalse(none.success)
        assertTrue(none.errorMessage, none.errorMessage!!.startsWith("Unknown database /data/c.db"))
    }

    @Test fun whenNoDatabaseWasReadTheReadFailsWithTheServersReasons() {
        val errors =
            JSONArray()
                .put(JSONObject().put("database", "/data/a.db").put("error", "malformed\nsecond"))
                .put(JSONObject().put("database", "/data/b.db").put("error", "locked"))
        val result = read(FakeHost(), variablesJson(errors = errors).put("databases", JSONArray()))
        assertFalse(result.success)
        assertEquals("No database was read: /data/a.db: malformed second; /data/b.db: locked", result.errorMessage)
        // No errors and no databases: nothing to explain, the template runs.
        assertTrue(read(FakeHost(), variablesJson().put("databases", JSONArray())).success)
    }

    @Test fun databasesTheServerDidNotReadAreSaidInTheSqlAndTheVariables() {
        val errors =
            JSONArray()
                .put(JSONObject().put("database", "/data/b.db").put("error", "malformed\nsecond line"))
                .put(JSONObject().put("database", "/data/c.db").put("error", "not read: time limit"))
        val host = FakeHost { vars, _ -> "SELECT ${(vars["database_errors"] as List<*>).size}, ${vars["truncated"]}" }
        val result = read(host, two(errors = errors, truncated = true, only = "/data/a.db"))
        assertEquals(
            "-- database: /data/a.db (the only database read)\n" +
                "-- not read: /data/b.db: malformed second line\n" +
                "-- not read: /data/c.db: not read: time limit\n" +
                "-- truncated: a list in the database variables stopped at the server's limit of 20000 rows\n" +
                "SELECT 2, true",
            result.text,
        )
        val clean = read(FakeHost { vars, _ -> "SELECT ${vars["truncated"]}" })
        assertEquals(ONLY_HEADER + "SELECT false", clean.text)
    }

    @Test fun aFailedOrUnreadableVariablesCallEndsTheRead() {
        val failing: (String, Map<String, Any?>) -> McpCallResult = { _, _ -> McpCallResult(false, "", "no such database") }
        val failed = SqlTemplateRead(FakeHost(), failing).run(mapOf("template" to "t.sql.peb"))
        assertEquals(McpCallResult(false, "", "no such database"), failed)
        val junk = SqlTemplateRead(FakeHost(), { _, _ -> McpCallResult(true, "<html>") }).run(mapOf("template" to "t.sql.peb"))
        assertFalse(junk.success)
        assertTrue(junk.errorMessage, junk.errorMessage!!.startsWith("${SqlTemplateRead.VARIABLES_TOOL} answered something that is not JSON"))
    }

    // AI Core keeps only the first PromptToolBudget.MAX_DESCRIPTION_CHARS (200) characters of a contributed description.
    @Test fun theFirst200CharactersOfTheDescriptionCarryWhatTheModelNeeds() {
        val head = SqlTemplateRead.TOOL.description.take(200)
        for (word in listOf("nothing is run", "No template: lists", "query or execute", "one statement at a time", "args", "-- not read", "-- truncated", "incomplete", "database", "optional")) {
            assertTrue("\"$word\" is not in the first 200 characters: $head", head.contains(word))
        }
        // The background follows, for the help page and any mode that shows the whole text.
        assertTrue(SqlTemplateRead.TOOL.description.length > 200)
        assertTrue(SqlTemplateRead.TOOL.description.contains("Pebble"))
    }

    @Test fun theDatabaseParameterSaysItIsOptionalAndAFilePathNotTheApp() {
        val schema = SqlTemplateRead.TOOL.inputSchema
        assertEquals(emptyList<String>(), schema["required"])
        val properties = schema["properties"] as Map<*, *>
        val text = (properties["database"] as Map<*, *>)["description"] as String
        for (word in listOf("Optional", "Omit", "only database", "list_databases", "more than one", "file path", "not the app")) {
            assertTrue("\"$word\" is not in: $text", text.contains(word))
        }
    }

    @Test fun everySuccessfulResultStartsWithTheDatabaseItRead() {
        // No argument and one database: it says the default was used.
        val defaulted = read(FakeHost())
        assertTrue(defaulted.text, defaulted.text.startsWith("-- database: /data/app.db (the app's only database)\nSELECT 1"))
        // An argument that names a database: it says it was given.
        val given = read(FakeHost(), two(), mapOf("database" to "/data/b.db"))
        assertTrue(given.text, given.text.startsWith("-- database: /data/b.db (given)\nSELECT 1"))
        // Ahead of the gap lines.
        val errors = JSONArray().put(JSONObject().put("database", "/data/b.db").put("error", "locked"))
        val gap = read(FakeHost(), two(errors = errors, truncated = true, only = "/data/a.db"))
        assertEquals(
            listOf("-- database: /data/a.db (the only database read)", "-- not read: /data/b.db: locked"),
            gap.text.lines().take(2),
        )
        assertTrue(gap.text, gap.text.lines()[2].startsWith("-- truncated"))
    }

    @Test fun aMoreThanLimitRowWithACutValueIsReportedAsMoreThanTheLimit() {
        val answer = queryAnswer(4, truncatedCells = 1)
        val over = call("distinct_values", "/data/app.db", "t", "c", 3L, answers = mapOf("query" to answer))
        assertFalse(over.success)
        assertEquals("t.sql.peb: more than 3 distinct values; raise the limit up to 999 or narrow the query", over.errorMessage)
        // Within the limit, a cut value still fails the function.
        val cut = call("distinct_values", "/data/app.db", "t", "c", 3L, answers = mapOf("query" to queryAnswer(3, truncatedCells = 1)))
        assertTrue(cut.errorMessage, cut.errorMessage!!.contains("the server cut 1 values"))
    }

    @Test fun theReasonADatabaseWasNotReadIsOneLineInTheError() {
        val reason = "disk image is malformed\n  at page 7\r\nrun recovery"
        val errors = JSONArray().put(JSONObject().put("database", "/data/b.db").put("error", reason))
        val result = read(FakeHost(), two(errors = errors, only = "/data/a.db").put("databases", JSONArray()), mapOf("database" to "/data/b.db"))
        assertFalse(result.success)
        assertEquals("/data/b.db was not read: disk image is malformed at page 7 run recovery", result.errorMessage)
    }

    /** Pebble's strict-variables failure for a root variable [name], as SqlTemplateService passes it on. */
    private fun pebbleMiss(name: String) =
        IllegalStateException("Root attribute [$name] does not exist or can not be accessed and strict variables is set to true. (line 3)")

    /** A template that reads each of [uses] from the variables, failing on one that is not set as Pebble does. */
    private fun reading(vararg uses: String) =
        FakeHost { vars, _ ->
            uses.forEach { if (it !in vars) throw pebbleMiss(it) }
            "SELECT 1"
        }

    @Test fun aTemplateThatUsesDbOnAnAppWithTwoDatabasesAndNoDatabaseGetsAnErrorThatSaysWhatToDo() {
        val result = read(reading("db"), two())
        assertFalse(result.success)
        assertEquals(
            "db is set only when database is given or the app has one database; this app has: /data/a.db, /data/b.db. " +
                "Call again with database set to one of them.",
            result.errorMessage,
        )
    }

    @Test fun theDbRuleDoesNotChangeWhatElseRenders() {
        // A template that only loops over databases renders, with no database named.
        val loops = FakeHost { vars, _ -> (vars["databases"] as List<*>).size.toString() }
        assertEquals("2", read(loops, two()).text)
        // Another unknown variable keeps Pebble's own message.
        val other = read(reading("missing"), two())
        assertFalse(other.success)
        assertEquals("t.sql.peb: ${pebbleMiss("missing").message}", other.errorMessage)
        // A database named, or the only one: db is set, so the template renders.
        assertTrue(read(reading("db"), two(only = "/data/b.db"), mapOf("database" to "/data/b.db")).success)
        assertTrue(read(reading("db"), two(only = "/data/a.db")).success)
        // db missing for another reason (a database named but not in the list) keeps Pebble's message too.
        val named = read(reading("db"), two(), mapOf("database" to "/data/c.db"))
        assertFalse(named.success)
        assertFalse(named.errorMessage!!, named.errorMessage!!.contains("Call again"))
    }

    @Test fun distinctValuesFailsWhenTheColumnHasMoreThanTheLimit() {
        val over = call("distinct_values", "/data/app.db", "t", "c", 3L, answers = mapOf("query" to queryAnswer(4)))
        assertFalse(over.success)
        assertEquals("t.sql.peb: more than 3 distinct values; raise the limit up to 999 or narrow the query", over.errorMessage)
        // Exactly the limit is complete.
        assertTrue(call("distinct_values", "/data/app.db", "t", "c", 3L, answers = mapOf("query" to queryAnswer(3))).success)
        val most = call("distinct_values", "/data/app.db", "t", "c", 999L, answers = mapOf("query" to queryAnswer(1000)))
        assertTrue(most.errorMessage, most.errorMessage!!.contains("more than 999 distinct values; narrow the query"))
        // sample_rows is a sample: fewer rows than exist is what it was asked for.
        assertTrue(call("sample_rows", "/data/app.db", "t", 3L, answers = mapOf("query" to queryAnswer(3))).success)
    }

    @Test fun distinctValuesTakesAColumnMapOrItsName() {
        val host =
            FakeHost { _, functions ->
                functions.getValue("distinct_values").call(listOf("/data/app.db", "t", mapOf("name" to "we\"ird"), 5L))
                "ok"
            }
        assertTrue(read(host, answers = mapOf("query" to queryAnswer(1))).success)
        assertEquals("SELECT DISTINCT \"we\"\"ird\" FROM \"t\" ORDER BY 1 LIMIT ?", calls.last().second["sql"])
        val bad = call("distinct_values", "/data/app.db", "t", mapOf("x" to 1))
        assertTrue(bad.errorMessage, bad.errorMessage!!.contains("argument 3 has no name"))
        assertTrue(call("distinct_values", "/data/app.db", "t", 5L).errorMessage!!.contains("argument 3 (column) must be a column"))
    }

    @Test fun aLimitIsAWholeNumberInRangeOrAbsent() {
        fun sample(limit: Any?) = call("sample_rows", "/data/app.db", "t", limit)
        fun maxRows() = calls.last { it.first == "query" }.second["max_rows"]
        assertTrue(sample(null).success)
        assertEquals(SqlTemplateRead.DEFAULT_LIMIT, maxRows())
        assertTrue(sample(5.0).success)
        assertEquals(5L, maxRows())
        assertTrue(sample(1000L).success)
        assertTrue(sample(1L).success)
        val message = "argument 3 (limit) must be a whole number from 1 to 1000"
        for (bad in listOf(0L, 1001L, -1L, 2.5, "5", "many", true, Double.NaN)) {
            val result = sample(bad)
            assertFalse("$bad", result.success)
            assertEquals("$bad", "t.sql.peb: $message", result.errorMessage)
        }
        // distinct_values stops one lower: it asks for a row more than its limit.
        val distinct = call("distinct_values", "/data/app.db", "t", "c", 1000L)
        assertEquals("t.sql.peb: argument 4 (limit) must be a whole number from 1 to 999", distinct.errorMessage)
    }

    @Test fun badArgumentsFailTheReadWithTheArgumentNamed() {
        fun failure(fn: String, vararg args: Any?) = call(fn, *args).errorMessage
        assertEquals("t.sql.peb: argument 1 must be a database or its path", failure("row_count", 5L, "t"))
        assertEquals("t.sql.peb: argument 1 has no path", failure("row_count", mapOf("name" to "x"), "t"))
        assertEquals("t.sql.peb: argument 2 must be a table or its name", failure("row_count", "/data/app.db", 7L))
        assertEquals("t.sql.peb: argument 2 has no name", failure("row_count", "/data/app.db", mapOf("path" to "x")))
        assertEquals("t.sql.peb: argument 2 (sql) must be a string", failure("suggest_indexes", "/data/app.db", null))
        assertEquals("t.sql.peb: argument 1 must be a database or its path", failure("integrity"))
    }

    @Test fun aRenderThatThrowsIllegalArgumentExceptionFailsTheRead() {
        val result = read(FakeHost(renderFails = IllegalArgumentException("path escapes the project")))
        assertFalse(result.success)
        assertEquals("path escapes the project", result.errorMessage)
    }

    // Code on the Go's own failures say nothing of the app: they come back as a failed result, never thrown, so
    // McpToolSource does not mark the debugger entry degraded for them.
    @Test fun failuresOfCodeOnTheGosServiceAreFailedResultsNotExceptions() {
        val listing = SqlTemplateRead(FakeHost(listFails = SecurityException("no permission")), app()).run(emptyMap())
        assertFalse(listing.success)
        assertEquals("Listing the project's templates: Code on the Go did not allow it: no permission", listing.errorMessage)

        val schemas = read(FakeHost(schemasFail = IllegalStateException("main thread")))
        assertEquals("Reading the project's Room schemas: Code on the Go could not do it: main thread", schemas.errorMessage)

        val stopped = read(FakeHost(renderFails = java.util.concurrent.CancellationException("plugin disabled")))
        assertFalse(stopped.success)
        assertTrue(stopped.errorMessage, stopped.errorMessage!!.contains("disabled or unloaded: plugin disabled"))

        val denied = read(FakeHost(renderFails = SecurityException("no permission")))
        assertEquals("Code on the Go did not allow it: no permission", denied.errorMessage)
        val state = read(FakeHost(renderFails = IllegalStateException("no project is open")))
        assertEquals("Code on the Go could not do it: no project is open", state.errorMessage)
        assertThrows(InterruptedException::class.java) { read(FakeHost(renderFails = InterruptedException())) }
    }

    // A named database is never swapped for another one. The server reads a given database under the very path
    // it was given (checkedPath), so an entry with another path is not the one asked for.
    @Test fun aNamedDatabaseTheServerReportedUnreadIsNotSwappedForTheOnlyOneRead() {
        val errors = JSONArray().put(JSONObject().put("database", "/data/b.db").put("error", "database is locked"))
        val result = read(FakeHost(), two(errors = errors, only = "/data/a.db"), mapOf("database" to "/data/b.db"))
        assertFalse(result.text, result.success)
        assertEquals("/data/b.db was not read: database is locked", result.errorMessage)
    }

    @Test fun aNamedDatabaseTheServerDidNotAnswerForIsNotSwappedForTheOnlyOneRead() {
        val result = read(FakeHost(), two(only = "/data/a.db"), mapOf("database" to "/data/b.db"))
        assertFalse(result.text, result.success)
        assertTrue(result.errorMessage, result.errorMessage!!.startsWith("Unknown database /data/b.db"))
        // Nor is another database's reason given as the named one's.
        val errors = JSONArray().put(JSONObject().put("database", "/data/a.db").put("error", "database is locked"))
        val other = read(FakeHost(), two(errors = errors).put("databases", JSONArray()), mapOf("database" to "/data/b.db"))
        assertTrue(other.errorMessage, other.errorMessage!!.startsWith("Unknown database /data/b.db"))
    }

    // The host stops waiting on a timeout but cannot stop a function blocked in a call to the app, so the read
    // cancels the call's handle; a failure of the app's own call is rethrown as it was, for the retry to see.
    @Test fun aRenderThatTimesOutOrFailsCancelsTheCall() {
        var cancels = 0
        fun readWith(host: FakeHost, answers: Map<String, JSONObject> = emptyMap()) =
            SqlTemplateRead(host, app(answers = answers), cancel = { cancels++ }).run(mapOf("template" to "t.sql.peb"))

        val timedOut = readWith(FakeHost(renderFails = SqlTemplateException("t.sql.peb: the render did not finish within 110000 ms", null)))
        assertFalse(timedOut.success)
        assertEquals("a timed-out render left its call running", 1, cancels)

        readWith(FakeHost(renderFails = IllegalStateException("no project is open")))
        assertEquals("a failed render left its call running", 2, cancels)

        readWith(FakeHost())
        assertEquals("a successful render cancelled its call", 2, cancels)

        val gone = ConnectException("refused")
        val thrower = FakeHost { _, functions -> functions.getValue("row_count").call(listOf("/data/app.db", "t")).toString() }
        assertThrows(ConnectException::class.java) {
            SqlTemplateRead(thrower, { name, _ ->
                if (name == SqlTemplateRead.VARIABLES_TOOL) McpCallResult(true, variablesJson().toString()) else throw gone
            }, cancel = { cancels++ }).run(mapOf("template" to "t.sql.peb"))
        }
        assertEquals("the app's own failure cancelled the call, which would stop its retry", 2, cancels)
    }

    // The call the read cancels on a timeout fails on the render thread, after the read has cancelled it. That failure
    // is the cancel's own doing: the read still fails with the timeout, and does not rethrow the dropped socket's
    // exception, which McpToolSource would record as the app failing. Deterministic: the cancel returns only once the
    // blocked function has thrown.
    @Test fun aCallTheReadCancelledDoesNotReplaceTheTimeout() {
        val blocked = java.util.concurrent.CountDownLatch(1)
        val dropped = java.util.concurrent.CountDownLatch(1)
        var function: Thread? = null
        val host =
            object : SqlTemplateService {
                override fun getRoomSchemas(): List<RoomSchema> = emptyList()

                override fun listTemplates(): List<String> = emptyList()

                override fun render(
                    templatePath: String,
                    variables: Map<String, *>,
                    functions: Map<String, SqlTemplateFunction>,
                    timeoutMillis: Long,
                ): String {
                    // The host's render thread, still in row_count when the host stops waiting.
                    function = Thread { runCatching { functions.getValue("row_count").call(listOf("/data/app.db", "t")) } }
                    function!!.start()
                    assertTrue("the function's call never started", blocked.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    throw SqlTemplateException("$templatePath: the render did not finish within 110000 ms", null)
                }
            }
        val read =
            SqlTemplateRead(host, { name, _ ->
                if (name == SqlTemplateRead.VARIABLES_TOOL) {
                    McpCallResult(true, variablesJson().toString())
                } else {
                    blocked.countDown()
                    // Bounded, so a read that never cancels fails the test rather than hanging it.
                    if (!dropped.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw AssertionError("the read never cancelled the call")
                    throw java.net.SocketException("Socket closed")
                }
            }, cancel = {
                dropped.countDown()
                function!!.join(10_000)
                assertFalse("the cancelled call did not end", function!!.isAlive)
            })

        val result = read.run(mapOf("template" to "t.sql.peb"))

        assertFalse(result.success)
        assertEquals("t.sql.peb: the render did not finish within 110000 ms", result.errorMessage)
    }
}
