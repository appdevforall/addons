package org.appdevforall.codeonthego.plugins.aiagentmcp.debugger

import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpConnections
import org.appdevforall.codeonthego.plugins.aiagentmcp.plugin.McpPlugin
import org.appdevforall.codeonthego.plugins.aiagentmcp.settings.McpServerStore
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.FakeMcpServer
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.FakeMcpServer.Companion.tool
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.FakeSharedPreferences
import org.appdevforall.codeonthego.plugins.aiagentmcp.tools.McpToolCatalog
import org.appdevforall.codeonthego.plugins.aiagentmcp.tools.McpToolSource
import org.appdevforall.codeonthego.plugins.security.KeystoreSecretStore
import org.appdevforall.codeonthego.plugins.services.ToolSourceRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test


/**
 * What the model is told for each SQLite debugger entry: tools that differ per app in name and
 * description, so two apps reporting for one project are never confused.
 */
class AppToolNamesTest {

    private val servers = mutableListOf<FakeMcpServer>()
    private val source = McpToolSource()
    private lateinit var plugin: McpPlugin

    @Before
    fun setUp() {
        val context = mockk<PluginContext>(relaxed = true)
        every { context.getPluginSharedPreferences(any()) } returns FakeSharedPreferences()
        plugin = McpPlugin().also { it.initialize(context) }
        // The Keystore is not there on the JVM; a hand-added server in these tests has no secrets.
        mockkObject(McpServerStore)
        every { McpServerStore.token(any()) } returns KeystoreSecretStore.Stored.Absent
        every { McpServerStore.headers(any()) } returns emptyMap()
    }

    @After
    fun tearDown() {
        source.close()
        AutomaticServers.install(null)
        McpConnections.closeAll()
        McpToolCatalog.clear()
        servers.forEach { it.stop() }
        plugin.dispose()
        unmockkObject(McpServerStore)
    }

    private fun fake(token: String, vararg tools: org.json.JSONObject) =
        FakeMcpServer(token, tools.toList()).also { servers += it }

    private fun offered(): Map<String, ToolSourceRegistry.ToolSpec> =
        source.listTools().associateBy { it.name }

    private fun invoke(name: String): ToolSourceRegistry.ToolOutcome =
        source.invoke(
            mockk<ToolSourceRegistry.ToolInvocation> {
                every { toolName } returns name
                every { arguments } returns emptyMap()
                every { callId } returns "call-1"
            }
        ).get(30, TimeUnit.SECONDS)

    private fun debuggerTools() = arrayOf(tool("list_databases", true), tool("run_sql", false), tool("unmarked", null))

    private fun connectAll(vararg apps: Pair<String, FakeMcpServer>, reversed: Boolean = false) {
        val endpoints = apps.map { (id, server) -> AutomaticEndpoint(id, server.port, server.token) }
        AutomaticServers.install { if (reversed) endpoints.reversed() else endpoints }
        AutomaticServers.servers().forEach { McpToolCatalog.connect(it) }
    }

    /** The exposed names by application ID, read from each description. */
    private fun byApp(): Map<String, Pair<String, String>> = offered().values.associate {
        it.description.substringBefore(" (SQLite debugger)") to (it.name to it.description)
    }

    @Test
    fun `two apps get distinct tool names and descriptions naming each app`() {
        connectAll(
            "com.example.notes" to fake("a", tool("query", true)),
            "com.example.shop" to fake("b", tool("query", true)),
        )

        val apps = byApp()
        assertEquals(setOf("com.example.notes", "com.example.shop"), apps.keys)
        assertEquals("db_notes_query", apps.getValue("com.example.notes").first)
        assertEquals("db_shop_query", apps.getValue("com.example.shop").first)
        assertEquals("com.example.notes (SQLite debugger): query", apps.getValue("com.example.notes").second)
    }

    @Test
    fun `apps sharing a last segment stay distinct and keep their names whatever the row order`() {
        val one = "com.alpha.notes"
        val two = "com.beta.notes"
        connectAll(one to fake("a", tool("query", true)), two to fake("b", tool("query", true)))
        val forward = byApp()
        assertEquals(2, forward.values.map { it.first }.toSet().size)
        assertTrue(forward.getValue(one).first.length <= 10 + "_query".length)

        AutomaticServers.install(null)
        McpToolCatalog.clear()
        servers.forEach { it.stop() }
        servers.clear()
        connectAll(one to fake("a", tool("query", true)), two to fake("b", tool("query", true)), reversed = true)

        assertEquals(forward, byApp())
    }

    /**
     * `com.a.db` and `com.d.db` share `db_db`, and `com.a.db`'s digest form is `db_ec81`, the plain
     * prefix of `com.c.ec81`. Were both to take it, the numbering that keeps tool names apart would
     * give `_2` to whichever app was read second, and a reordered read would hand `db_ec81_query`
     * to the other app's database.
     */
    @Test
    fun `an app whose digest prefix is another app's plain prefix keeps its names whatever the row order`() {
        val apps = listOf("com.a.db", "com.d.db", "com.c.ec81")
        connectAll(*apps.map { it to fake(it, tool("query", true)) }.toTypedArray())
        val forward = byApp()
        assertEquals(apps.toSet(), forward.keys)
        assertEquals("db_ec81_query", forward.getValue("com.c.ec81").first)
        assertEquals(3, forward.values.map { it.first }.toSet().size)

        AutomaticServers.install(null)
        McpToolCatalog.clear()
        servers.forEach { it.stop() }
        servers.clear()
        connectAll(*apps.map { it to fake(it, tool("query", true)) }.toTypedArray(), reversed = true)

        assertEquals(forward, byApp())
    }

    @Test
    fun `an app listed between two reads of the server list cannot break the listing`() {
        connectAll(
            "com.example.notes" to fake("a", tool("query", true)),
            "com.example.shop" to fake("b", tool("query", true)),
        )
        val full = McpServers.all()
        val before = full.filter { AutomaticServers.applicationIdOf(it.id) == "com.example.notes" }
        // A second read would see the newly listed app; the listing must not make one.
        mockkObject(McpServers)
        try {
            every { McpServers.all() } returnsMany listOf(before, full) andThen full

            assertEquals(setOf("db_notes_query"), source.listTools().map { it.name }.toSet())
            verify(exactly = 1) { McpServers.all() }
        } finally {
            unmockkObject(McpServers)
        }
    }

    @Test
    fun `a single app still works and a hand-added server keeps its name and description`() {
        val debugger = fake("a", tool("query", true))
        connectAll("com.example.notes" to debugger)
        val mine = fake("", tool("claims", true))
        val handAdded = McpServerStore.saveDetails(
            McpServerStore.newServer("Company Docs", "http://127.0.0.1:${mine.port}/mcp")
        )
        McpToolCatalog.connect(handAdded)
        McpServerStore.setToolEnabled(handAdded.id, "claims", true)

        val specs = offered()
        assertEquals(setOf("db_notes_query", "company_do_claims"), specs.keys)
        assertEquals("claims", specs.getValue("company_do_claims").description)
        val outcome = invoke("db_notes_query")
        assertTrue(outcome.errorMessage, outcome.isSuccess)
    }

    /**
     * The first 200 characters of `read_sql_template`'s description as it is offered for [app], which is all of it
     * that AI Core puts in the prompt (PromptToolBudget.MAX_DESCRIPTION_CHARS in AI-Core). The offered text starts
     * with the app's own prefix, so the window is measured with it.
     */
    private fun templateHeadFor(app: String): String {
        connectAll(app to fake("t", tool(SqlTemplateRead.VARIABLES_TOOL, true)))
        val description = offered().values.single { it.name.endsWith(SqlTemplateRead.TOOL_NAME) }.description
        assertTrue(description, description.startsWith("$app (SQLite debugger): "))
        return description.take(200)
    }

    /** What the model must not miss: nothing runs, a partial result says so, and how to run the SQL. */
    private val templateEssentials = listOf(
        "nothing is run", "-- not read", "-- truncated", "incomplete", "query or execute", "one statement at a time", "args",
    )

    @Test
    fun `read_sql_template's prompt window keeps the essentials for a long application ID`() {
        val head = templateHeadFor("com.example.longer.application.id")
        for (word in templateEssentials) assertTrue("\"$word\" is not in the first 200 characters: $head", head.contains(word))
    }

    @Test
    fun `read_sql_template's prompt window also says how to list templates for a usual application ID`() {
        val head = templateHeadFor("com.example.myapplication")
        for (word in templateEssentials + "No template: lists") {
            assertTrue("\"$word\" is not in the first 200 characters: $head", head.contains(word))
        }
    }
}
