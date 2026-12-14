package org.appdevforall.codeonthego.plugins.aiagentmcp.debugger

import org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpTool
import org.appdevforall.codeonthego.plugins.aiagentmcp.tools.McpServerHealth
import org.appdevforall.codeonthego.plugins.aiagentmcp.tools.McpToolCatalog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AutomaticServersTest {

    @After
    fun reset() = AutomaticServers.install(null)

    private fun endpoint(app: String = "com.example.app", port: Int = 4000, token: String = "t1") =
        AutomaticEndpoint(app, port, token)

    @Test
    fun `no endpoint means no entry and no error`() {
        AutomaticServers.install { emptyList() }
        assertTrue(AutomaticServers.servers().isEmpty())
        assertTrue(McpServers.all().isEmpty())
    }

    @Test
    fun `a host that refuses or lacks the service means no entry and no error`() {
        AutomaticServers.install { throw SecurityException("no permission") }
        assertTrue(AutomaticServers.servers().isEmpty())
    }

    @Test
    fun `an endpoint becomes a loopback entry with its token held in memory`() {
        AutomaticServers.install { listOf(endpoint(port = 4321, token = "secret")) }

        val server = AutomaticServers.servers().single()
        assertEquals("http://127.0.0.1:4321/mcp", server.url)
        assertTrue(server.automatic)
        assertTrue(server.enabled)
        assertEquals("secret", AutomaticServers.token(server.id))
        assertFalse("secret" in server.toString())
    }

    @Test
    fun `the entry disappears when the app stops reporting`() {
        var current = listOf(endpoint())
        AutomaticServers.install { current }
        assertEquals(1, AutomaticServers.servers().size)

        current = emptyList()
        assertTrue(AutomaticServers.refresh())
        assertTrue(AutomaticServers.servers().isEmpty())
    }

    @Test
    fun `refresh reports a change only when port or token differ`() {
        var current = listOf(endpoint())
        AutomaticServers.install { current }
        assertFalse(AutomaticServers.refresh())

        current = listOf(endpoint(port = 4001))
        assertTrue(AutomaticServers.refresh())
        current = listOf(endpoint(port = 4001, token = "t2"))
        assertTrue(AutomaticServers.refresh())
        assertEquals("t2", AutomaticServers.token(AutomaticServers.idFor("com.example.app")))
    }

    @Test
    fun `a relaunch keeps the old tools and switches until the new process lists`() {
        var current = listOf(endpoint())
        AutomaticServers.install { current }
        val id = AutomaticServers.idFor("com.example.app")
        AutomaticServers.recordTools(id, endpoint(), listOf(McpTool("query", "", readOnlyHint = true)))

        current = listOf(endpoint(port = 4002))
        AutomaticServers.refresh()

        val server = AutomaticServers.servers().single()
        assertEquals(listOf("query"), server.knownTools)
        assertEquals(setOf("query"), server.enabledTools)
        assertTrue(server.url.endsWith(":4002/mcp"))
    }

    @Test
    fun `a relaunch asks the owner to list the new endpoint at once`() {
        var current = listOf(endpoint())
        val asked = mutableListOf<String>()
        AutomaticServers.install { current }
        AutomaticServers.addEndpointListener { asked += it }

        assertFalse(AutomaticServers.refresh())
        assertTrue(asked.isEmpty())

        current = listOf(endpoint(port = 4002, token = "t2"))
        AutomaticServers.refresh()
        assertEquals(listOf(AutomaticServers.idFor("com.example.app")), asked)
    }

    /**
     * The plugin registers its endpoint listener on activation, before it installs the source, and
     * lists every entry itself straight after the install. A listener told of each entry by the
     * install's read would list each one a second time.
     */
    @Test
    fun `the install's first read tells no endpoint listener and a later change does`() {
        var current = listOf(endpoint(), endpoint(app = "com.example.other", port = 4001))
        val asked = mutableListOf<String>()
        val listener: (String) -> Unit = { asked += it }
        AutomaticServers.addEndpointListener(listener)
        try {
            AutomaticServers.install { current }
            assertEquals(2, AutomaticServers.servers().size)
            assertEquals("the install's read told the listener", emptyList<String>(), asked)

            current = listOf(endpoint(port = 4002, token = "t2"), endpoint(app = "com.example.other", port = 4001))
            AutomaticServers.refresh()
            assertEquals(listOf(AutomaticServers.idFor("com.example.app")), asked)
        } finally {
            AutomaticServers.removeEndpointListener(listener)
        }
    }

    @Test
    fun `a relaunch lets the probe ask an entry that had refused its credential`() {
        var current = listOf(endpoint())
        AutomaticServers.install { current }
        val id = AutomaticServers.idFor("com.example.app")
        McpServerHealth.degraded(id, "refused", refused = true)

        current = listOf(endpoint(token = "t2"))
        AutomaticServers.refresh()
        assertFalse(McpServerHealth.of(id)!!.refused)
        McpServerHealth.forget(id)
    }

    @Test
    fun `a tool list fetched from a replaced endpoint is dropped`() {
        var current = listOf(endpoint())
        AutomaticServers.install { current }
        val id = AutomaticServers.idFor("com.example.app")
        val old = endpoint()
        AutomaticServers.recordTools(id, old, listOf(McpTool("fresh", "")))

        current = listOf(endpoint(port = 4002))
        AutomaticServers.refresh()
        assertFalse(AutomaticServers.recordTools(id, old, listOf(McpTool("stale", ""))))

        assertEquals(listOf("fresh"), AutomaticServers.servers().single().knownTools)
        assertTrue(AutomaticServers.recordTools(id, endpoint(port = 4002), listOf(McpTool("newer", ""))))
        assertEquals(listOf("newer"), AutomaticServers.servers().single().knownTools)
    }

    @Test
    fun `a failed read keeps the entries as they were`() {
        var failing = false
        AutomaticServers.install {
            if (failing) throw IllegalStateException("db closed")
            listOf(endpoint())
        }
        val id = AutomaticServers.idFor("com.example.app")
        AutomaticServers.recordTools(id, endpoint(), listOf(McpTool("q", "", readOnlyHint = true)))

        failing = true
        assertFalse(AutomaticServers.refresh())

        val server = AutomaticServers.servers().single()
        assertEquals(listOf("q"), server.knownTools)
        assertEquals("t1", AutomaticServers.token(id))
    }

    /** A host whose plugin-api differs from this plugin's: an Error, which `catch (Exception)` misses. */
    @Test
    fun `a read that throws a linkage error keeps the entries as they were`() {
        var failing = false
        AutomaticServers.install {
            if (failing) throw AbstractMethodError("DebuggerEndpointService.getEndpoints")
            listOf(endpoint())
        }
        val id = AutomaticServers.idFor("com.example.app")
        AutomaticServers.recordTools(id, endpoint(), listOf(McpTool("q", "", readOnlyHint = true)))

        failing = true
        val changed = try {
            AutomaticServers.refresh()
        } catch (e: LinkageError) {
            fail("refresh let $e escape to its caller's coroutine")
            return
        }

        assertFalse(changed)
        val server = AutomaticServers.servers().single()
        assertEquals(listOf("q"), server.knownTools)
        assertEquals("t1", AutomaticServers.token(id))
    }

    /**
     * The probe's refresh and a failing call's retry can overlap. The read that started first
     * returns the endpoint from before the relaunch, and here it finishes last.
     */
    @Test
    fun `an older read that finishes last does not store over a newer one`() {
        val olderEntered = CountDownLatch(1)
        val releaseOlder = CountDownLatch(1)
        val reads = AtomicInteger()
        AutomaticServers.install {
            when (reads.incrementAndGet()) {
                1 -> listOf(endpoint(port = 4000))
                2 -> {
                    olderEntered.countDown()
                    releaseOlder.await(10, TimeUnit.SECONDS)
                    listOf(endpoint(port = 4000))
                }
                else -> listOf(endpoint(port = 4001, token = "t2"))
            }
        }
        val id = AutomaticServers.idFor("com.example.app")
        var olderChanged = true
        val older = thread { olderChanged = AutomaticServers.refresh() }
        assertTrue("the older read never started", olderEntered.await(10, TimeUnit.SECONDS))

        assertTrue(AutomaticServers.refresh())
        releaseOlder.countDown()
        older.join(10_000)

        assertEquals(4001, AutomaticServers.endpoint(id)?.port)
        assertEquals("t2", AutomaticServers.token(id))
        assertFalse(olderChanged)
    }

    /** The process failing, not the read: the IDE's handler has to see it, not a log line every 20 s. */
    @Test
    fun `a read that throws an OutOfMemoryError reaches the caller`() {
        var failing = false
        AutomaticServers.install {
            if (failing) throw OutOfMemoryError("reading the debugger endpoints")
            listOf(endpoint())
        }

        failing = true
        val thrown = assertThrows(OutOfMemoryError::class.java) { AutomaticServers.refresh() }

        assertEquals("reading the debugger endpoints", thrown.message)
    }

    /** The listener added on activation tells the host, so it can fail like a host call. */
    @Test
    fun `a change listener that throws an OutOfMemoryError reaches the caller`() {
        var current = listOf(endpoint())
        AutomaticServers.install { current }
        val listener: () -> Unit = { throw OutOfMemoryError("telling the agent") }
        AutomaticServers.addChangeListener(listener)
        try {
            current = listOf(endpoint(port = 4001))

            assertThrows(OutOfMemoryError::class.java) { AutomaticServers.refresh() }
        } finally {
            AutomaticServers.removeChangeListener(listener)
        }
    }

    /** Guarded like the change listeners: the process failing is not a relist that failed. */
    @Test
    fun `an endpoint listener that throws an OutOfMemoryError reaches the caller`() {
        var current = listOf(endpoint())
        AutomaticServers.install { current }
        val listener: (String) -> Unit = { throw OutOfMemoryError("relisting a relaunched app") }
        AutomaticServers.addEndpointListener(listener)
        try {
            current = listOf(endpoint(port = 4001))

            assertThrows(OutOfMemoryError::class.java) { AutomaticServers.refresh() }
        } finally {
            AutomaticServers.removeEndpointListener(listener)
        }
    }

    /** The other half of that guard: a host whose plugin-api differs costs only the one listener. */
    @Test
    fun `an endpoint listener that throws a linkage error costs only its own call`() {
        var current = listOf(endpoint())
        AutomaticServers.install { current }
        val asked = mutableListOf<String>()
        val failing: (String) -> Unit = { throw AbstractMethodError("ToolSourceRegistry.notifyToolsChanged") }
        val working: (String) -> Unit = { asked += it }
        AutomaticServers.addEndpointListener(failing)
        AutomaticServers.addEndpointListener(working)
        try {
            current = listOf(endpoint(port = 4001))

            assertTrue(AutomaticServers.refresh())
            assertEquals(listOf(AutomaticServers.idFor("com.example.app")), asked)
        } finally {
            AutomaticServers.removeEndpointListener(failing)
            AutomaticServers.removeEndpointListener(working)
        }
    }

    @Test
    fun `an entry that disappears has its health and cached tools forgotten`() {
        var current = listOf(endpoint())
        AutomaticServers.install { current }
        val id = AutomaticServers.idFor("com.example.app")
        McpServerHealth.available(id)

        current = emptyList()
        AutomaticServers.refresh()

        assertNull(McpServerHealth.of(id))
        assertTrue(McpToolCatalog.tools(id).isEmpty())
    }

    @Test
    fun `only readOnlyHint core tools of the automatic entry start on`() {
        AutomaticServers.install { listOf(endpoint()) }
        val id = AutomaticServers.idFor("com.example.app")
        AutomaticServers.recordTools(
            id,
            endpoint(),
            listOf(
                McpTool("query", "", readOnlyHint = true),
                McpTool("get_stats", "", readOnlyHint = true),
                McpTool("get_schema", "", readOnlyHint = false),
                McpTool("get_events", ""),
            ),
        )

        val server = AutomaticServers.servers().single()
        assertEquals(listOf("query", "get_stats", "get_schema", "get_events"), server.knownTools)
        assertEquals(setOf("query"), server.enabledTools)
        assertEquals(listOf("query"), server.activeTools)
    }

    @Test
    fun `the four core tools start on and the other four stay known but off`() {
        AutomaticServers.install { listOf(endpoint()) }
        val names = listOf(
            "list_connections", "list_databases", "get_schema", "query",
            "explain_query_plan", "get_stats", "integrity_check", "get_events",
        )
        AutomaticServers.recordTools(
            AutomaticServers.idFor("com.example.app"),
            endpoint(),
            names.map { McpTool(it, "", readOnlyHint = true) },
        )

        val server = AutomaticServers.servers().single()
        assertEquals(names, server.knownTools)
        assertEquals(setOf("list_databases", "get_schema", "query", "get_events"), server.enabledTools)
    }
}
