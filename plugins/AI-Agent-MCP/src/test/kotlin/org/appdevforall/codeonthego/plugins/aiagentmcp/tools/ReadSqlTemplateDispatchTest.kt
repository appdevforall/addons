package org.appdevforall.codeonthego.plugins.aiagentmcp.tools

import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.ServiceRegistry
import org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpConnections
import org.appdevforall.codeonthego.plugins.aiagentmcp.debugger.AutomaticEndpoint
import org.appdevforall.codeonthego.plugins.aiagentmcp.debugger.AutomaticServers
import org.appdevforall.codeonthego.plugins.aiagentmcp.plugin.McpPlugin
import org.appdevforall.codeonthego.plugins.aiagentmcp.settings.McpServer
import org.appdevforall.codeonthego.plugins.aiagentmcp.settings.McpServerStore
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.FakeMcpServer
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.FakeMcpServer.Companion.tool
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.FakeSharedPreferences
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.stringsXmlContext
import org.appdevforall.codeonthego.plugins.security.KeystoreSecretStore
import org.appdevforall.codeonthego.plugins.services.RoomSchema
import org.appdevforall.codeonthego.plugins.services.SqlTemplateException
import org.appdevforall.codeonthego.plugins.services.SqlTemplateFunction
import org.appdevforall.codeonthego.plugins.services.SqlTemplateService
import org.appdevforall.codeonthego.plugins.services.ToolSourceRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * `read_sql_template` as [McpToolSource] runs it (ADFA-7302): the call reaches the plugin's own tool and not the
 * server's, and only a call that reached the app says the app answered. A listing, a Code on the Go without the
 * API, and a failure of Code on the Go's own service say nothing of the app, so they leave its health alone.
 */
class ReadSqlTemplateDispatchTest {

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var server: FakeMcpServer
    private lateinit var plugin: McpPlugin
    private lateinit var services: ServiceRegistry
    private lateinit var entry: McpServer
    private lateinit var source: McpToolSource

    private class Host(
        val listFails: Exception? = null,
        val renderFails: Exception? = null,
        /** Runs in place of the template, with its functions, when set. */
        val script: ((Map<String, SqlTemplateFunction>) -> String)? = null,
    ) : SqlTemplateService {
        override fun getRoomSchemas(): List<RoomSchema> = emptyList()

        override fun listTemplates(): List<String> = listFails?.let { throw it } ?: listOf("sqlite/a.sql.peb")

        override fun render(
            templatePath: String,
            variables: Map<String, *>,
            functions: Map<String, SqlTemplateFunction>,
            timeoutMillis: Long,
        ): String =
            renderFails?.let { throw it }
                ?: script?.invoke(functions)
                ?: "SELECT 1 -- ${(variables["app"] as Map<*, *>)["package"]}"
    }

    @Before
    fun setUp() {
        services = mockk(relaxed = true)
        val context = mockk<PluginContext>(relaxed = true)
        every { context.getPluginSharedPreferences(any()) } returns FakeSharedPreferences()
        every { context.androidContext } returns stringsXmlContext()
        every { context.services } returns services
        plugin = McpPlugin().also { it.initialize(context) }
        mockkObject(McpServerStore)
        every { McpServerStore.token(any()) } returns KeystoreSecretStore.Stored.Absent
        every { McpServerStore.headers(any()) } returns emptyMap()
        val variables =
            JSONObject()
                .put("app", JSONObject().put("package", "com.example.notes"))
                .put("device", JSONObject())
                .put("databases", JSONArray())
                .put("errors", JSONArray())
        server =
            FakeMcpServer(
                "",
                listOf(tool("query", true), tool("get_template_variables", true)),
                answers = mapOf("get_template_variables" to variables.toString()),
                held = setOf("query"),
            )
        AutomaticServers.install { listOf(AutomaticEndpoint("com.example.notes", server.port, "t")) }
        entry = AutomaticServers.servers().single()
        McpToolCatalog.connect(entry)
        source = McpToolSource(executor)
    }

    @After
    fun tearDown() {
        server.release.countDown()
        executor.shutdownNow()
        AutomaticServers.install(null)
        McpConnections.closeAll()
        McpToolCatalog.clear()
        McpServerHealth.clear()
        server.stop()
        plugin.dispose()
        unmockkObject(McpServerStore)
    }

    private fun invoke(arguments: Map<String, Any?>): ToolSourceRegistry.ToolOutcome {
        val name = source.listTools().map { it.name }.single { it.endsWith("read_sql_template") }
        return source.invoke(
            mockk<ToolSourceRegistry.ToolInvocation> {
                every { toolName } returns name
                every { this@mockk.arguments } returns arguments
                every { callId } returns "call-1"
            },
        ).get(10, TimeUnit.SECONDS)
    }

    private fun state() = McpServerHealth.of(entry.id)?.state

    @Test
    fun `a template read renders through the host with the app's variables and records the app available`() {
        every { services.get(SqlTemplateService::class.java) } returns Host()
        McpServerHealth.degraded(entry.id, "earlier failure")

        val outcome = invoke(mapOf("template" to "sqlite/a.sql.peb"))

        assertTrue(outcome.errorMessage, outcome.isSuccess)
        assertEquals("SELECT 1 -- com.example.notes", outcome.output)
        assertEquals("the app answered", McpServerHealth.State.AVAILABLE, state())
    }

    @Test
    fun `listing the templates does not mark a degraded app available`() {
        every { services.get(SqlTemplateService::class.java) } returns Host()
        McpServerHealth.degraded(entry.id, "the app stopped answering")

        val outcome = invoke(emptyMap())

        assertTrue(outcome.errorMessage, outcome.isSuccess)
        assertEquals("""{"templates":["sqlite/a.sql.peb"]}""", outcome.output)
        assertEquals("only Code on the Go was asked", McpServerHealth.State.DEGRADED, state())
    }

    @Test
    fun `a failure of Code on the Go's own service does not degrade the app`() {
        every { services.get(SqlTemplateService::class.java) } returns Host(listFails = SecurityException("no permission"))
        val listing = invoke(emptyMap())
        assertFalse(listing.isSuccess)
        assertTrue(listing.errorMessage, listing.errorMessage!!.contains("no permission"))
        assertEquals(McpServerHealth.State.AVAILABLE, state())

        every { services.get(SqlTemplateService::class.java) } returns
            Host(renderFails = java.util.concurrent.CancellationException("plugin disabled"))
        val render = invoke(mapOf("template" to "sqlite/a.sql.peb"))
        assertFalse(render.isSuccess)
        assertTrue(render.errorMessage, render.errorMessage!!.contains("plugin disabled"))
        assertEquals(McpServerHealth.State.AVAILABLE, state())
    }

    @Test
    fun `a Code on the Go without the template API says so and leaves the app's health alone`() {
        every { services.get(SqlTemplateService::class.java) } throws NoClassDefFoundError("SqlTemplateService")

        val outcome = invoke(mapOf("template" to "sqlite/a.sql.peb"))

        assertFalse(outcome.isSuccess)
        assertEquals(
            "This version of Code on the Go cannot render SQL templates. Update it to use read_sql_template.",
            outcome.errorMessage,
        )
        assertEquals(McpServerHealth.State.AVAILABLE, state())
    }

    @Test
    fun `no template service at all says so too`() {
        every { services.get(SqlTemplateService::class.java) } returns null

        val outcome = invoke(mapOf("template" to "sqlite/a.sql.peb"))

        assertFalse(outcome.isSuccess)
        assertTrue(outcome.errorMessage, outcome.errorMessage!!.startsWith("This version of Code on the Go cannot render SQL templates"))
    }

    @Test
    fun `a failing template service lookup says so and leaves the app's health alone`() {
        every { services.get(SqlTemplateService::class.java) } throws SecurityException("permission revoked")

        val outcome = invoke(mapOf("template" to "sqlite/a.sql.peb"))

        assertFalse(outcome.isSuccess)
        assertTrue(outcome.errorMessage, outcome.errorMessage!!.contains("permission revoked"))
        assertEquals("the app was never contacted", McpServerHealth.State.AVAILABLE, state())
    }

    @Test
    fun `a render that times out while a function waits on the app cancels that call`() {
        val finished = CountDownLatch(1)
        val outcome = AtomicReference<Result<Any?>>()
        every { services.get(SqlTemplateService::class.java) } returns
            Host(script = { functions ->
                // The host's render thread: still in the function when the host gives up waiting.
                thread(name = "sql-template-render") {
                    outcome.set(runCatching { functions.getValue("row_count").call(listOf("/data/app.db", "t")) })
                    finished.countDown()
                }
                assertTrue("the function's call never reached the app", server.entered.await(10, TimeUnit.SECONDS))
                throw SqlTemplateException("sqlite/a.sql.peb: the render did not finish within 110000 ms", null)
            })

        val read = invoke(mapOf("template" to "sqlite/a.sql.peb"))

        assertFalse(read.isSuccess)
        assertTrue(
            "the function's call to the app kept running after the read ended",
            finished.await(5, TimeUnit.SECONDS),
        )
        assertTrue("the abandoned call answered", outcome.get().isFailure)
        assertTrue(read.errorMessage, read.errorMessage!!.contains("did not finish within"))
        assertEquals("the cancelled call was taken for the app failing", McpServerHealth.State.AVAILABLE, state())
    }

    @Test
    fun `an interrupt during the template service lookup is not reported as Code on the Go failing`() {
        every { services.get(SqlTemplateService::class.java) } throws InterruptedException("plugin unloading")

        val outcome = invoke(mapOf("template" to "sqlite/a.sql.peb"))

        assertFalse(outcome.isSuccess)
        assertFalse(
            "the interrupt was swallowed as a lookup failure: ${outcome.errorMessage}",
            outcome.errorMessage.orEmpty().startsWith("Finding Code on the Go's template service"),
        )
        // A stop (a user's cancel, the plugin unloading), not a failure: the call says it was cancelled, and the app,
        // never contacted, stays available.
        assertEquals("The call to ${entry.name} was cancelled.", outcome.errorMessage)
        assertEquals("the interrupt was taken for the app failing", McpServerHealth.State.AVAILABLE, state())
    }

    @Test
    fun `an interrupt during the render says the call was cancelled and leaves the app's health alone`() {
        every { services.get(SqlTemplateService::class.java) } returns Host(renderFails = InterruptedException("call cancelled"))

        val outcome = invoke(mapOf("template" to "sqlite/a.sql.peb"))

        assertFalse(outcome.isSuccess)
        assertEquals("The call to ${entry.name} was cancelled.", outcome.errorMessage)
        assertEquals("the interrupt was taken for the app failing", McpServerHealth.State.AVAILABLE, state())
    }
}
