package org.appdevforall.codeonthego.plugins.aiagentmcp.debugger

import org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpSession
import org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpTool
import org.appdevforall.codeonthego.plugins.aiagentmcp.transport.McpExchangeListener
import org.appdevforall.codeonthego.plugins.aiagentmcp.transport.McpHttpClient
import java.net.HttpURLConnection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rule is read from a real `tools/list` reply, so the JSON types are the ones a server sends. */
class ReadOnlyHintParsingTest {

    private fun listed(annotations: Any?, present: Boolean = true): McpTool {
        val tool = JSONObject().put("name", "t")
        if (present) tool.put("annotations", annotations)
        val http = object : McpHttpClient() {
            override fun post(
                url: String,
                token: String,
                body: JSONObject,
                sessionId: String?,
                protocolVersion: String?,
                extraHeaders: Map<String, String>,
                onConnected: (HttpURLConnection) -> Unit,
                beforeSend: () -> Unit,
                exchangeListener: McpExchangeListener,
            ): Response {
                val result = when (body.optString("method")) {
                    "initialize" -> JSONObject().put("protocolVersion", "2026-07-28")
                    "tools/list" -> JSONObject().put("tools", JSONArray().put(tool))
                    else -> return Response(null, null)
                }
                val reply = JSONObject().put("jsonrpc", "2.0").put("id", body.opt("id")).put("result", result)
                return Response(reply.toString(), null)
            }
        }
        return McpSession("http://127.0.0.1:1/mcp", { org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpCredentials("", emptyMap()) }, http)
            .listTools().single()
    }

    private fun hint(value: Any?) = listed(JSONObject().put("readOnlyHint", value))

    @Test fun `boolean true is read only`() = assertTrue(hint(true).readOnlyHint)

    @Test fun `boolean false is not`() = assertFalse(hint(false).readOnlyHint)

    @Test fun `missing hint is not`() = assertFalse(listed(JSONObject()).readOnlyHint)

    @Test fun `missing annotations is not`() = assertFalse(listed(null, present = false).readOnlyHint)

    @Test fun `string true is not`() = assertFalse(hint("true").readOnlyHint)

    @Test fun `number one is not`() = assertFalse(hint(1).readOnlyHint)

    @Test fun `json null is not`() = assertFalse(hint(JSONObject.NULL).readOnlyHint)

    @Test
    fun `trust enables exactly the core tools that declared true`() {
        val tools = listOf(
            McpTool("query", "", readOnlyHint = true),
            McpTool("get_schema", ""),
            McpTool("get_stats", "", readOnlyHint = true),
        )
        assertEquals(setOf("query"), ReadOnlyTrust.enabledTools(tools))
    }

    @Test
    fun `the core tools are exactly these five`() {
        assertEquals(setOf("list_databases", "get_schema", "query", "get_events", "read_sql_template"), ReadOnlyTrust.CORE_TOOLS)
    }

    @Test
    fun `execute is off unless writes are allowed, whatever its hint`() {
        val tools = listOf(McpTool("query", "", readOnlyHint = true), McpTool("execute", "", readOnlyHint = true))
        assertEquals(setOf("query"), ReadOnlyTrust.enabledTools(tools))
        assertEquals(setOf("query", "execute"), ReadOnlyTrust.enabledTools(tools, allowWrites = true))
        assertEquals(setOf("execute"), ReadOnlyTrust.enabledTools(listOf(McpTool("execute", "")), allowWrites = true))
    }

    @Test
    fun `allowing writes switches on no other tool`() {
        val tools = listOf(McpTool("get_stats", "", readOnlyHint = true), McpTool("run_sql", ""))
        assertEquals(emptySet<String>(), ReadOnlyTrust.enabledTools(tools, allowWrites = true))
    }

    @Test
    fun `execute is never read-only, even claiming the hint`() {
        assertFalse(ReadOnlyTrust.isReadOnly(McpTool("execute", "", readOnlyHint = true)))
        assertTrue(ReadOnlyTrust.isReadOnly(McpTool("query", "", readOnlyHint = true)))
        assertFalse(ReadOnlyTrust.isReadOnly(McpTool("query", "")))
        assertEquals(setOf("execute"), ReadOnlyTrust.WRITE_TOOLS)
    }

    @Test
    fun `a query tool that is not read only stays off`() {
        val tools = listOf(McpTool("query", "", readOnlyHint = false), McpTool("list_databases", ""))
        assertEquals(emptySet<String>(), ReadOnlyTrust.enabledTools(tools))
    }
}
