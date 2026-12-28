package org.appdevforall.sqliteexplorer.core

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class McpClientCancelTest {
    private var server: HttpServer? = null

    @After
    fun stop() {
        server?.stop(0)
    }

    private fun reply(id: Any, result: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString()

    /** A debugger that answers the handshake, then stalls tools/call number [stallCall] until the test ends and answers the rest. */
    private fun stallingServer(stalled: CountDownLatch, release: CountDownLatch, calls: AtomicInteger, stallCall: Int = 1): Int {
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also { server = it }
        // One thread per request: the stalled call must not block the ones after it.
        http.executor = Executors.newCachedThreadPool { r -> Thread(r).also { it.isDaemon = true } }
        http.createContext("/") { exchange ->
            val request = JSONObject(exchange.requestBody.readBytes().decodeToString())
            val body =
                when (request.optString("method")) {
                    "initialize" -> {
                        exchange.responseHeaders.add("Mcp-Session-Id", "s")
                        reply(request.get("id"), JSONObject().put("protocolVersion", "2025-06-18"))
                    }
                    "notifications/initialized" -> ""
                    else -> {
                        if (calls.incrementAndGet() == stallCall) {
                            stalled.countDown()
                            release.await(30, TimeUnit.SECONDS)
                        }
                        reply(request.get("id"), JSONObject().put("structuredContent", JSONObject().put("ok", true)).put("isError", false))
                    }
                }
            val bytes = body.toByteArray()
            runCatching {
                exchange.sendResponseHeaders(if (body.isEmpty()) 202 else 200, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
            }
            exchange.close()
        }
        http.start()
        return http.address.port
    }

    @Test
    fun `cancelling a stalled call frees the client at once and reports a cancel, not a failure`() {
        val stalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val port = stallingServer(stalled, release, AtomicInteger())
        // A read timeout far above the test's wait: only the cancel can end the call in time.
        val client = McpClient(port, "tok", LoopbackTransport(readTimeoutMs = 60_000))
        val token = CancelToken()

        var outcome: Throwable? = null
        val first = thread { outcome = runCatching { client.withToken(token) { client.callTool("integrity_check") } }.exceptionOrNull() }
        assertTrue("the server never saw the call", stalled.await(10, TimeUnit.SECONDS))

        token.cancel()
        first.join(5_000)
        val started = System.nanoTime()
        val second = runCatching { client.callTool("get_schema") }
        release.countDown()

        assertTrue("the cancelled call is still blocked", !first.isAlive)
        assertTrue("expected a cancel but got $outcome", outcome is CancellationException)
        assertTrue("the next call waited ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 5_000_000_000L)
        assertEquals(true, second.getOrThrow().getBoolean("ok"))
    }

    @Test
    fun `a cancel between the handshake's requests stops the call before the next one`() {
        val token = CancelToken()
        val methods = mutableListOf<String>()
        val transport =
            object : HttpTransport {
                override fun post(port: Int, headers: Map<String, String>, body: String): HttpReply {
                    val json = JSONObject(body)
                    methods += json.optString("method")
                    // The user leaves the page right after the app answers initialize: no connection is open now.
                    if (methods.size == 1) token.cancel()
                    return when (json.optString("method")) {
                        "initialize" -> HttpReply(200, "s", reply(json.get("id"), JSONObject().put("protocolVersion", "2025-06-18")))
                        "notifications/initialized" -> HttpReply(202, null, "")
                        else -> HttpReply(200, null, reply(json.get("id"), JSONObject().put("structuredContent", JSONObject()).put("isError", false)))
                    }
                }
            }
        val client = McpClient(1, "tok", transport)

        val e = runCatching { client.withToken(token) { client.callTool("get_schema") } }.exceptionOrNull()

        assertTrue("expected a cancel but got $e", e is CancellationException)
        assertEquals(listOf("initialize"), methods)

        // The half-made session is dropped: a call with a fresh token starts the handshake again.
        methods.clear()
        client.withToken(CancelToken()) { client.callTool("get_schema") }
        assertEquals(listOf("initialize", "notifications/initialized", "tools/call"), methods)
    }

    @Test
    fun `a call cancelled before it starts, or before its connection exists, ends at once`() {
        val stalled = CountDownLatch(1)
        val release = CountDownLatch(1).also { it.countDown() }
        val calls = AtomicInteger()
        val port = stallingServer(stalled, release, calls)
        val client = McpClient(port, "tok", LoopbackTransport())
        val token = CancelToken().also { it.cancel() }

        assertTrue(runCatching { client.withToken(token) { client.callTool("get_schema") } }.exceptionOrNull() is CancellationException)
        // The transport alone, cancelled before it connects: disconnect() would do nothing, the flag must stop it.
        assertThrows(IOException::class.java) { LoopbackTransport().post(port, emptyMap(), "{}", token) }
        assertEquals(0, calls.get())
    }

    @Test
    fun `a cancel of a finished call does not reach the call that follows it`() {
        val stalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Call A answers at once; call B, the server's second, stalls.
        val port = stallingServer(stalled, release, AtomicInteger(), stallCall = 2)
        val client = McpClient(port, "tok", LoopbackTransport(readTimeoutMs = 60_000))
        val a = CancelToken()
        val b = CancelToken()
        assertEquals(true, client.withToken(a) { client.callTool("get_schema") }.getBoolean("ok"))

        var outcome: Result<JSONObject>? = null
        val second = thread { outcome = runCatching { client.withToken(b) { client.callTool("get_stats") } } }
        assertTrue("the server never saw call B", stalled.await(10, TimeUnit.SECONDS))
        a.cancel()
        release.countDown()
        second.join(5_000)

        assertTrue("call B was cancelled by call A's token: $outcome", outcome?.isSuccess == true)
    }
}
