package org.appdevforall.codeonthego.plugins.aiagentmcp.client

import org.appdevforall.codeonthego.plugins.aiagentmcp.debugger.AutomaticEndpoint
import org.appdevforall.codeonthego.plugins.aiagentmcp.debugger.AutomaticServers
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.FakeMcpServer
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.FakeMcpServer.Companion.tool
import org.appdevforall.codeonthego.plugins.aiagentmcp.tools.McpToolCatalog
import org.junit.After
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A call that read a SQLite debugger entry before its app moved to a new port must not close the
 * session for the new port.
 */
class MovedEndpointSessionTest {

    private val app = "com.example.app"
    private val servers = mutableListOf<FakeMcpServer>()

    @After
    fun tearDown() {
        AutomaticServers.install(null)
        McpConnections.closeAll()
        McpToolCatalog.clear()
        servers.forEach { it.stop() }
    }

    @Test
    fun `a call with the entry's old URL leaves the new port's session open`() {
        val old = FakeMcpServer("old-token", listOf(tool("list_tables", true)), sessionId = "s1")
            .also { servers += it }
        val moved = FakeMcpServer("new-token", listOf(tool("list_tables", true)), sessionId = "s2")
            .also { servers += it }
        var stored = listOf(AutomaticEndpoint(app, old.port, "old-token"))
        AutomaticServers.install { stored }
        val readBeforeTheMove = AutomaticServers.servers().single()

        stored = listOf(AutomaticEndpoint(app, moved.port, "new-token"))
        assertTrue(AutomaticServers.refresh())
        val entry = AutomaticServers.servers().single()
        val current = McpConnections.withSession(entry) { session -> session.also { it.listTools() } }
        assertTrue("the session opened against the new port", moved.requests.any { it.httpMethod == "POST" })

        McpConnections.withSession(readBeforeTheMove) { }

        assertTrue(
            "the new port's session was not ended",
            moved.requests.none { it.httpMethod == "DELETE" },
        )
        assertSame(
            "the new port's session is still the stored one",
            current,
            McpConnections.withSession(entry) { it },
        )
    }
}
