package org.appdevforall.sqliteexplorer.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplorerTest {
    /** Records each tools/call and answers it with an empty query page. */
    private class Recorder : HttpTransport {
        val calls = mutableListOf<JSONObject>()

        override fun post(port: Int, headers: Map<String, String>, body: String): HttpReply {
            val json = JSONObject(body)
            return when (json.optString("method")) {
                "initialize" -> HttpReply(200, "s", reply(json, JSONObject().put("protocolVersion", "2025-06-18")))
                "notifications/initialized" -> HttpReply(202, null, "")
                else -> {
                    calls += json.getJSONObject("params")
                    val page = JSONObject().put("columns", JSONArray()).put("column_types", JSONArray()).put("rows", JSONArray()).put("storage_classes", JSONArray())
                    HttpReply(200, null, reply(json, JSONObject().put("structuredContent", page).put("isError", false)))
                }
            }
        }

        private fun reply(request: JSONObject, result: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", request.get("id")).put("result", result).toString()
    }

    @Test
    fun `browsing a table quotes its name and pages with offset and max_rows`() {
        val recorder = Recorder()
        Explorer(McpClient(1, "t", recorder)).rows("/db/a.db", "odd \"name\"", offset = 200, pageSize = 100)

        val call = recorder.calls.single()
        assertEquals("query", call.getString("name"))
        val args = call.getJSONObject("arguments")
        assertEquals("/db/a.db", args.getString("database"))
        assertEquals("SELECT * FROM \"odd \"\"name\"\"\"", args.getString("sql"))
        assertEquals(200, args.getLong("offset"))
        assertEquals(100, args.getInt("max_rows"))
    }

    @Test
    fun `a page size outside the server's limit is refused before calling`() {
        val recorder = Recorder()
        val explorer = Explorer(McpClient(1, "t", recorder))
        assertThrows(IllegalArgumentException::class.java) { explorer.query("/d", "SELECT 1", 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { explorer.query("/d", "SELECT 1", 0, 1001) }
        assertTrue(recorder.calls.isEmpty())
    }

    @Test
    fun `the integrity check asks for a full check only when told`() {
        val recorder = Recorder()
        val explorer = Explorer(McpClient(1, "t", recorder))
        runCatching { explorer.integrity("/d", full = false) }
        runCatching { explorer.integrity("/d", full = true) }
        assertEquals(listOf(false, true), recorder.calls.map { it.getJSONObject("arguments").getBoolean("full") })
    }

    @Test
    fun `the endpoint is chosen by the remembered app, else the only one, else the user picks`() {
        val old = Endpoint("com.example.old", 1000, "a", updatedAtMillis = 1)
        val new = Endpoint("com.example.new", 2000, "b", updatedAtMillis = 2)

        assertSame(EndpointChoice.Outcome.NoneReported, EndpointChoice.choose(emptyList(), null))
        assertSame(old, (EndpointChoice.choose(listOf(old), null) as EndpointChoice.Outcome.One).endpoint)
        assertSame(old, (EndpointChoice.choose(listOf(new, old), "com.example.old") as EndpointChoice.Outcome.One).endpoint)
        val several = EndpointChoice.choose(listOf(old, new), "com.example.gone") as EndpointChoice.Outcome.Several
        assertEquals(listOf(new, old), several.endpoints)
    }

    @Test
    fun `an app the server refuses is not remembered, so the next Connect still asks`() {
        val stale = Endpoint("com.example.stale", 1000, "oldtoken", updatedAtMillis = 2)
        val other = Endpoint("com.example.other", 2000, "b", updatedAtMillis = 1)
        var remembered: String? = null
        // A well-formed token that the app's server rejects: Connection.use accepts it, the first request fails.
        val refusing = HttpTransport { _, _, _ -> HttpReply(401, null, "") }

        val failed = FailedEndpoints()
        // The commit follows a successful call only, so a refused one never reaches it.
        assertThrows(TokenRejectedException::class.java) {
            Explorer(McpClient(stale.port, stale.token, refusing)).databases()
        }
        // The real guarantee, that a failed load never commits, is in load()'s success callback; it has no UI test.
        assertNull(remembered)
        assertTrue(EndpointChoice.choose(listOf(stale, other), remembered) is EndpointChoice.Outcome.Several)

        failed.mark(other)
        EndpointChoice.commitVerified(other.applicationId, failed) { remembered = it }
        assertEquals("com.example.other", remembered)
        assertTrue(failed.snapshot().isEmpty())
    }

    @Test
    fun `an endpoint that just failed and is still listed unchanged is stale`() {
        val e = Endpoint("com.example.app", 1000, "a", updatedAtMillis = 1)

        val outcome = EndpointChoice.choose(listOf(e), remembered = null, failed = setOf(Endpoint(e.applicationId, e.port, e.token, e.updatedAtMillis)))

        assertEquals(listOf(e), (outcome as EndpointChoice.Outcome.Stale).endpoints)
    }

    @Test
    fun `an app that reported again after failing is not stale`() {
        val e = Endpoint("com.example.app", 1000, "a", updatedAtMillis = 1)
        val again = Endpoint(e.applicationId, 2000, "b", 5)

        val outcome = EndpointChoice.choose(listOf(again), remembered = null, failed = setOf(Endpoint(e.applicationId, e.port, e.token, e.updatedAtMillis)))

        assertSame(again, (outcome as EndpointChoice.Outcome.One).endpoint)
    }

    @Test
    fun `a stale endpoint is left out when others are listed, even if it is the remembered one`() {
        val e = Endpoint("com.example.app", 1000, "a", updatedAtMillis = 1)
        val f = Endpoint("com.example.other", 2000, "b", updatedAtMillis = 2)
        val g = Endpoint("com.example.third", 3000, "c", updatedAtMillis = 3)

        val one = EndpointChoice.choose(listOf(e, f), remembered = e.applicationId, failed = setOf(Endpoint(e.applicationId, e.port, e.token, e.updatedAtMillis)))
        assertSame(f, (one as EndpointChoice.Outcome.One).endpoint)

        val several = EndpointChoice.choose(listOf(e, f, g), remembered = null, failed = setOf(Endpoint(e.applicationId, e.port, e.token, e.updatedAtMillis)))
        assertEquals(listOf(g, f), (several as EndpointChoice.Outcome.Several).endpoints)
    }

    @Test
    fun `an endpoint whose only change is its time is not stale`() {
        val e = Endpoint("com.example.app", 1000, "a", updatedAtMillis = 1)

        val outcome = EndpointChoice.choose(listOf(Endpoint(e.applicationId, e.port, e.token, 2)), remembered = null, failed = setOf(Endpoint(e.applicationId, e.port, e.token, e.updatedAtMillis)))

        assertTrue(outcome is EndpointChoice.Outcome.One)
    }

    @Test
    fun `two failed apps give stale, not one then the other`() {
        val a = Endpoint("com.example.a", 1000, "a", updatedAtMillis = 1)
        val b = Endpoint("com.example.b", 2000, "b", updatedAtMillis = 2)

        val outcome = EndpointChoice.choose(listOf(a, b), remembered = null, failed = setOf(Endpoint(a.applicationId, a.port, a.token, a.updatedAtMillis), Endpoint(b.applicationId, b.port, b.token, b.updatedAtMillis)))

        assertEquals(listOf(b, a), (outcome as EndpointChoice.Outcome.Stale).endpoints)
    }

    @Test
    fun `an endpoint prints without its token`() {
        assertFalse(Endpoint("com.example.app", 1000, "s3cret-token", 1).toString().contains("s3cret-token"))
    }

    @Test
    fun `the failed set forgets what is no longer listed, what was retried and what answered`() {
        val a = Endpoint("com.example.a", 1000, "a", 1)
        val b = Endpoint("com.example.b", 2000, "b", 2)
        val c = Endpoint("com.example.c", 3000, "c", 3)
        val failed = FailedEndpoints()
        listOf(a, b, c).forEach { failed.mark(Endpoint(it.applicationId, it.port, it.token, it.updatedAtMillis)) }
        assertEquals(setOf(a, b, c), failed.snapshot())
        assertEquals(0, failed.countUsable(listOf(a, b)))

        // c reported again (new port), so its old entry is gone; a and b are still listed.
        failed.retainListed(listOf(a, b, Endpoint(c.applicationId, 3999, "c2", 4)))
        assertEquals(setOf(a, b), failed.snapshot())
        assertEquals(1, failed.countUsable(listOf(a, b, c)))

        failed.forget(listOf(Endpoint(a.applicationId, a.port, a.token, a.updatedAtMillis)))
        assertEquals(setOf(b), failed.snapshot())

        failed.forgetApp("com.example.b")
        assertTrue(failed.snapshot().isEmpty())
    }

    @Test
    fun `switching after a timeout needs another listed app that has not failed`() {
        val a = Endpoint("com.example.a", 1000, "a", 1)
        val b = Endpoint("com.example.b", 2000, "b", 2)
        val failed = FailedEndpoints()

        assertEquals(0, failed.countOthers(listOf(a), "com.example.a"))
        assertEquals(1, failed.countOthers(listOf(a, b), "com.example.a"))
        failed.mark(b)
        assertEquals(0, failed.countOthers(listOf(a, b), "com.example.a"))
    }
}
