package org.appdevforall.codeonthego.plugins.aiagentmcp.tools

import org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpCallResult
import org.appdevforall.codeonthego.plugins.aiagentmcp.debugger.ReadOnlyTrust
import org.appdevforall.codeonthego.plugins.aiagentmcp.debugger.SqlTemplateRead
import org.appdevforall.codeonthego.plugins.aiagentmcp.settings.McpServer
import org.appdevforall.codeonthego.plugins.services.SqlTemplateException
import org.appdevforall.codeonthego.plugins.services.SqlTemplateFunction
import org.appdevforall.codeonthego.plugins.services.SqlTemplateService
import org.appdevforall.codeonthego.plugins.services.RoomSchema
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which of an entry's tools a template's functions may call (ADFA-7302). The SQLite debugger entry has no user
 * switches yet, so a template reaches the read-only tools its functions use, and never a write tool; once an entry's
 * switches are the user's, a tool switched off is refused without contacting the app.
 */
class TemplateToolAccessTest {

    /** Today's debugger entry: its switches are computed, and hold only the core tools. */
    private val debugger =
        McpServer(
            id = "auto:com.example",
            name = "com.example",
            url = "http://127.0.0.1:1/mcp",
            knownTools = listOf("query", "execute", "get_template_variables", "integrity_check", "suggest_indexes", "lint_foreign_keys"),
            enabledTools = ReadOnlyTrust.CORE_TOOLS + ReadOnlyTrust.WRITE_TOOLS,
            automatic = true,
        )

    /** An entry whose switches the user chose: only `query` is on. */
    private val chosen = debugger.copy(id = "s1", name = "Notes app", automatic = false, enabledTools = setOf("query"))

    private var appCalls = 0

    private fun call(server: McpServer, name: String): McpCallResult =
        TemplateToolAccess.call(
            server,
            name,
            refused = { McpCallResult(false, "", "$name is switched off for ${server.name}") },
        ) {
            appCalls++
            McpCallResult(true, "{}")
        }

    @Test
    fun `the template variables are always allowed, as read_sql_template's own input`() {
        assertTrue(TemplateToolAccess.allows(debugger, SqlTemplateRead.VARIABLES_TOOL))
        assertTrue(TemplateToolAccess.allows(chosen, SqlTemplateRead.VARIABLES_TOOL))
    }

    @Test
    fun `on today's debugger entry the read-only tools a template calls are allowed though not switched on`() {
        for (name in SqlTemplateRead.FUNCTION_TOOLS) {
            assertTrue(name, TemplateToolAccess.allows(debugger, name))
        }
        assertFalse("integrity_check is never in the computed switches", "integrity_check" in debugger.enabledTools)
        assertTrue(call(debugger, "suggest_indexes").success)
        assertEquals(1, appCalls)
    }

    @Test
    fun `a write tool is never allowed on today's debugger entry, even with writes switched on`() {
        assertTrue("execute" in debugger.enabledTools)
        for (name in ReadOnlyTrust.WRITE_TOOLS) {
            assertFalse(name, TemplateToolAccess.allows(debugger, name))
        }
        assertFalse(call(debugger, "execute").success)
        assertEquals("the app was contacted", 0, appCalls)
    }

    @Test
    fun `with user-chosen switches a tool switched off is refused and the app is not contacted`() {
        val refused = call(chosen, "suggest_indexes")

        assertFalse(refused.success)
        assertEquals("suggest_indexes is switched off for Notes app", refused.errorMessage)
        assertEquals("the app was contacted", 0, appCalls)
        assertTrue(call(chosen, "query").success)
        assertTrue(call(chosen, SqlTemplateRead.VARIABLES_TOOL).success)
        assertEquals(2, appCalls)
    }

    @Test
    fun `a refused function fails the render with the refusal`() {
        val host =
            object : SqlTemplateService {
                override fun getRoomSchemas(): List<RoomSchema> = emptyList()

                override fun listTemplates(): List<String> = emptyList()

                override fun render(
                    templatePath: String,
                    variables: Map<String, *>,
                    functions: Map<String, SqlTemplateFunction>,
                    timeoutMillis: Long,
                ): String =
                    try {
                        functions.getValue("lint_foreign_keys").call(listOf("/data/app.db")).toString()
                    } catch (e: Exception) {
                        throw SqlTemplateException("$templatePath: line 1: ${e.message}", e)
                    }
            }
        val variables =
            JSONObject()
                .put("databases", JSONArray().put(JSONObject().put("path", "/data/app.db")))
                .put("errors", JSONArray())

        val result =
            SqlTemplateRead(host, { name, _ ->
                TemplateToolAccess.call(chosen, name, refused = { McpCallResult(false, "", "$name is switched off for Notes app") }) {
                    appCalls++
                    McpCallResult(true, variables.toString())
                }
            }).run(mapOf("template" to "t.sql.peb"))

        assertFalse(result.success)
        assertTrue(result.errorMessage, result.errorMessage!!.contains("lint_foreign_keys is switched off for Notes app"))
        assertEquals("only the variables were fetched", 1, appCalls)
    }
}
