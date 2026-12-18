package org.appdevforall.codeonthego.plugins.aiagentmcp.testing

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import org.json.JSONArray
import org.json.JSONObject

/**
 * A loopback MCP server for tests: answers the handshake, `tools/list` and `tools/call` over
 * plain JSON, and 401 unless the bearer token is [token] (any request when it is empty). A call's text names the port that served
 * it, so a test can tell which endpoint a call reached.
 *
 * Every request is recorded in [requests], and a non-null [sessionId] is handed out on `initialize`,
 * so a test can see the `DELETE` a closing session sends and which token it carried.
 *
 * @param tools the `tools/list` entries.
 * @param sessionId the `Mcp-Session-Id` to assign, or null for a server without sessions.
 * @param failing tools whose `tools/call` answers `isError` with the mapped text, by tool name.
 * @param answers tools whose `tools/call` answers with the mapped text in place of "served by", by tool name.
 * @param held tools whose `tools/call` counts down [entered], then waits for [release] before it answers, as a slow
 *   app does. With any, requests are served on a pool, so a held call does not hold up the others.
 */
class FakeMcpServer(
    val token: String,
    private val tools: List<JSONObject>,
    private val sessionId: String? = null,
    private val failing: Map<String, String> = emptyMap(),
    private val answers: Map<String, String> = emptyMap(),
    private val held: Set<String> = emptySet(),
) {

    /** Counted down when a [held] tool's call arrives. */
    val entered = java.util.concurrent.CountDownLatch(1)

    /** Lets every [held] call answer; at the latest, each answers after 30 seconds. */
    val release = java.util.concurrent.CountDownLatch(1)

    /**
     * One request as the server saw it.
     * @property headerNames the names of every header it carried, in lower case.
     * @property customHeaders the first value of each `X-*` header it carried, by lower-case name,
     *   so a test can tell the value a header was sent with, not only that it was sent.
     */
    data class Seen(
        val httpMethod: String,
        val authorization: String?,
        val headerNames: Set<String> = emptySet(),
        val customHeaders: Map<String, String> = emptyMap(),
    )

    val requests = java.util.concurrent.CopyOnWriteArrayList<Seen>()

    /** Serves requests when any call is [held], so a held call does not hold up the others; [stop] shuts it down. */
    private val pool: java.util.concurrent.ExecutorService? =
        if (held.isNotEmpty()) java.util.concurrent.Executors.newCachedThreadPool() else null

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/mcp") { exchange ->
            requests += Seen(
                exchange.requestMethod,
                exchange.requestHeaders.getFirst("Authorization"),
                exchange.requestHeaders.keys.mapTo(mutableSetOf()) { it.lowercase() },
                exchange.requestHeaders.entries
                    .filter { (name, _) -> name.startsWith("x-", ignoreCase = true) }
                    .associate { (name, values) -> name.lowercase() to values.first() },
            )
            if (exchange.requestMethod == "DELETE") {
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
                return@createContext
            }
            val request = JSONObject(exchange.requestBody.use { String(it.readBytes()) })
            val id = request.opt("id")
            if (request.optString("method") == "tools/call" && request.optJSONObject("params")?.optString("name") in held) {
                entered.countDown()
                release.await(30, java.util.concurrent.TimeUnit.SECONDS)
            }
            if (token.isNotEmpty() && exchange.requestHeaders.getFirst("Authorization") != "Bearer $token") {
                exchange.sendResponseHeaders(401, -1)
            } else if (id == null) {
                exchange.sendResponseHeaders(202, -1)
            } else {
                val result = when (request.getString("method")) {
                    "initialize" -> JSONObject()
                        .put("protocolVersion", "2025-03-26")
                        .put("serverInfo", JSONObject().put("name", "fake"))
                    "tools/list" -> JSONObject().put("tools", JSONArray(tools))
                    "tools/call" -> failing[request.getJSONObject("params").optString("name")]?.let { error ->
                        JSONObject()
                            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", error)))
                            .put("isError", true)
                    } ?: JSONObject().put(
                        "content",
                        JSONArray().put(
                            JSONObject().put("type", "text")
                                .put("text", answers[request.getJSONObject("params").optString("name")] ?: "served by $port"),
                        ),
                    )
                    else -> JSONObject()
                }
                val bytes = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
                    .toString().toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                if (sessionId != null && request.getString("method") == "initialize") {
                    exchange.responseHeaders.add("Mcp-Session-Id", sessionId)
                }
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            exchange.close()
        }
        if (pool != null) executor = pool
        start()
    }

    val port: Int get() = server.address.port

    /** Stops the server, then its pool: stopping an HttpServer leaves the executor it was given running. */
    fun stop() {
        try {
            server.stop(0)
        } finally {
            // A held call still waiting for [release] is interrupted rather than left for its 30 seconds.
            pool?.shutdownNow()
        }
    }

    companion object {
        fun tool(name: String, readOnlyHint: Boolean?): JSONObject = JSONObject()
            .put("name", name)
            .put("description", name)
            .put("inputSchema", JSONObject().put("type", "object"))
            .also { if (readOnlyHint != null) it.put("annotations", JSONObject().put("readOnlyHint", readOnlyHint)) }
    }
}
