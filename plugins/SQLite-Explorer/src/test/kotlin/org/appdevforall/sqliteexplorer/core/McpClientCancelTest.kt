package org.appdevforall.sqliteexplorer.core

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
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

    /** A debugger that answers the handshake, then stalls the first tools/call until the test ends and answers the rest. */
    private fun stallingServer(stalled: CountDownLatch, release: CountDownLatch, calls: AtomicInteger): Int {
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
                        if (calls.incrementAndGet() == 1) {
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

        var outcome: Throwable? = null
        val first = thread { outcome = runCatching { client.callTool("integrity_check") }.exceptionOrNull() }
        assertTrue("the server never saw the call", stalled.await(10, TimeUnit.SECONDS))

        client.cancel()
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
    fun `a cancel with no call in flight does not spoil the next call`() {
        val stalled = CountDownLatch(1)
        val release = CountDownLatch(1).also { it.countDown() }
        val client = McpClient(stallingServer(stalled, release, AtomicInteger()), "tok", LoopbackTransport())

        client.cancel()

        assertEquals(true, client.callTool("get_schema").getBoolean("ok"))
    }
}
