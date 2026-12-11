package org.appdevforall.sqliteexplorer.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private fun result(request: JSONObject, result: JSONObject) =
    JSONObject().put("jsonrpc", "2.0").put("id", request.get("id")).put("result", result).toString()

class McpClientTest {
    /** Answers like the debugger's server: a session on initialize, 202 for notifications, scripted replies after. */
    private class FakeServer(val replies: MutableList<(JSONObject) -> HttpReply> = mutableListOf()) : HttpTransport {
        val requests = mutableListOf<Pair<Map<String, String>, JSONObject>>()
        var sessions = 0

        override fun post(port: Int, headers: Map<String, String>, body: String): HttpReply {
            val json = JSONObject(body)
            requests += headers to json
            return when (json.optString("method")) {
                "initialize" -> {
                    sessions++
                    HttpReply(200, "session-$sessions", result(json, JSONObject().put("protocolVersion", "2025-06-18")))
                }
                "notifications/initialized" -> HttpReply(202, null, "")
                else -> replies.removeAt(0)(json)
            }
        }
    }

    private fun toolOk(structured: JSONObject): (JSONObject) -> HttpReply =
        { request -> HttpReply(200, null, result(request, JSONObject().put("content", org.json.JSONArray()).put("structuredContent", structured).put("isError", false))) }

    @Test
    fun `the first call starts a session, then sends the token, session and protocol version`() {
        val server = FakeServer(mutableListOf(toolOk(JSONObject().put("databases", org.json.JSONArray()))))
        val result = McpClient(4321, "tok", server).callTool("list_databases")

        assertEquals(0, result.getJSONArray("databases").length())
        assertEquals(listOf("initialize", "notifications/initialized", "tools/call"), server.requests.map { it.second.optString("method") })
        val (initHeaders, _) = server.requests[0]
        assertEquals("Bearer tok", initHeaders["Authorization"])
        assertNull(initHeaders["Mcp-Session-Id"])
        val (callHeaders, call) = server.requests[2]
        assertEquals("Bearer tok", callHeaders["Authorization"])
        assertEquals("session-1", callHeaders["Mcp-Session-Id"])
        assertEquals("2025-06-18", callHeaders["MCP-Protocol-Version"])
        assertEquals("list_databases", call.getJSONObject("params").getString("name"))
    }

    @Test
    fun `a tool error becomes a ToolException with its text and details`() {
        val server =
            FakeServer(
                mutableListOf({ request ->
                    val body =
                        JSONObject()
                            .put("content", org.json.JSONArray().put(JSONObject().put("type", "text").put("text", "no such table: x")))
                            .put("structuredContent", JSONObject().put("sqlite_code", 1))
                            .put("isError", true)
                    HttpReply(200, null, result(request, body))
                }),
            )

        val e = assertThrows(ToolException::class.java) { McpClient(1, "tok", server).callTool("query") }
        assertEquals("no such table: x", e.message)
        assertEquals(1, e.details!!.getInt("sqlite_code"))
    }

    @Test
    fun `a rejected token says so`() {
        val server = object : HttpTransport {
            override fun post(port: Int, headers: Map<String, String>, body: String) = HttpReply(401, null, "")
        }
        assertThrows(TokenRejectedException::class.java) { McpClient(1, "tok", server).callTool("list_databases") }
    }

    @Test
    fun `an expired session is started again once and the call retried`() {
        val server = FakeServer()
        server.replies += { HttpReply(404, null, "") }
        server.replies += toolOk(JSONObject().put("ok", true))

        val result = McpClient(1, "tok", server).callTool("get_stats")

        assertTrue(result.getBoolean("ok"))
        assertEquals(2, server.sessions)
        assertEquals("session-2", server.requests.last().first["Mcp-Session-Id"])
    }

    @Test
    fun `a JSON-RPC error is reported`() {
        val server = FakeServer(mutableListOf({ request ->
            HttpReply(200, null, JSONObject().put("jsonrpc", "2.0").put("id", request.get("id")).put("error", JSONObject().put("code", -32602).put("message", "Unknown tool: x")).toString())
        }))
        val e = assertThrows(McpException::class.java) { McpClient(1, "tok", server).callTool("x") }
        assertEquals("Unknown tool: x", e.message)
    }

    @Test
    fun `a result without structuredContent is refused as an older server`() {
        val server = FakeServer(mutableListOf({ request -> HttpReply(200, null, result(request, JSONObject().put("content", org.json.JSONArray()))) }))
        assertThrows(McpException::class.java) { McpClient(1, "tok", server).callTool("list_databases") }
    }

    @Test
    fun `a token that could forge a header is refused before any request`() {
        val server = FakeServer()
        assertThrows(IllegalArgumentException::class.java) { McpClient(1, "tok\r\nX-Evil: 1", server) }
        assertThrows(IllegalArgumentException::class.java) { McpClient(1, "", server) }
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun `a failed initialized notification leaves no session, so the next call starts over`() {
        var failNotification = true
        val server = FakeServer()
        val transport = object : HttpTransport {
            override fun post(port: Int, headers: Map<String, String>, body: String): HttpReply {
                if (JSONObject(body).optString("method") == "notifications/initialized" && failNotification) {
                    failNotification = false
                    server.requests += headers to JSONObject(body)
                    return HttpReply(500, null, "")
                }
                return server.post(port, headers, body)
            }
        }
        server.replies += toolOk(JSONObject().put("ok", true))
        val client = McpClient(1, "tok", transport)

        assertThrows(McpException::class.java) { client.callTool("get_stats") }
        val result = client.callTool("get_stats")

        assertTrue(result.getBoolean("ok"))
        assertEquals(2, server.sessions)
        assertEquals(
            listOf("initialize", "notifications/initialized", "initialize", "notifications/initialized", "tools/call"),
            server.requests.map { it.second.optString("method") },
        )
    }

    @Test
    fun `an HTTP error shows the server's JSON-RPC message, not its raw body`() {
        val busy = object : HttpTransport {
            override fun post(port: Int, headers: Map<String, String>, body: String) =
                HttpReply(503, null, JSONObject().put("jsonrpc", "2.0").put("id", JSONObject.NULL).put("error", JSONObject().put("code", -32000).put("message", "Too many connections")).toString())
        }
        val e = assertThrows(McpException::class.java) { McpClient(1, "tok", busy).callTool("list_databases") }
        assertEquals("The app's server answered HTTP 503: Too many connections", e.message)

        val plain = object : HttpTransport {
            override fun post(port: Int, headers: Map<String, String>, body: String) = HttpReply(500, null, "boom")
        }
        val e2 = assertThrows(McpException::class.java) { McpClient(1, "tok", plain).callTool("list_databases") }
        assertEquals("The app's server answered HTTP 500: boom", e2.message)
    }

    @Test
    fun `an initialize error that carries a session header leaves no session, so the next call starts again`() {
        val methods = mutableListOf<String>()
        val sessionsSent = mutableListOf<String?>()
        var initializes = 0
        val transport =
            HttpTransport { _, headers, body ->
                val json = JSONObject(body)
                methods += json.optString("method")
                sessionsSent += headers["Mcp-Session-Id"]
                when (json.optString("method")) {
                    "initialize" ->
                        if (++initializes == 1) {
                            val error = JSONObject().put("jsonrpc", "2.0").put("id", json.get("id")).put("error", JSONObject().put("message", "busy"))
                            HttpReply(200, "half", error.toString())
                        } else {
                            HttpReply(200, "good", result(json, JSONObject().put("protocolVersion", "2025-06-18")))
                        }
                    "notifications/initialized" -> HttpReply(202, null, "")
                    else -> toolOk(JSONObject())(json)
                }
            }
        val client = McpClient(1, "tok", transport)

        assertThrows(McpException::class.java) { client.callTool("get_schema") }
        methods.clear()
        sessionsSent.clear()
        client.callTool("get_schema")

        assertEquals(listOf("initialize", "notifications/initialized", "tools/call"), methods)
        // The half-made session "half" is not sent with the new handshake.
        assertNull(sessionsSent.first())
    }
}
