package org.appdevforall.sqliteexplorer.core

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CancellationException

/** The server refused or failed the request itself: bad token, unknown session, malformed reply. */
open class McpException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The server rejected the token: the app restarted and has a new one, which Code on the Go learns when it reports. */
class TokenRejectedException : McpException("The app refused the stored token.")

/** A tool ran and reported an error, such as a SQL error. [details] is the tool's structured detail, if any. */
class ToolException(message: String, val details: JSONObject?) : McpException(message)

/** Cancels one [McpClient.callTool], and only that one: see [McpClient.withToken]. Safe to cancel from any thread. */
class CancelToken {
    @Volatile
    var cancelled = false
        private set

    /** Set by the transport while a request of this call is on the wire: aborts it. */
    @Volatile
    internal var onCancel: (() -> Unit)? = null

    fun cancel() {
        cancelled = true
        onCancel?.invoke()
    }

    internal fun check() {
        if (cancelled) throw CancellationException("The call was cancelled.")
    }
}

/**
 * A minimal MCP client for the database debugger: `initialize`, then `tools/call`.
 *
 * Calls run one at a time ([callTool] is synchronized) and block, so callers keep them off the main thread.
 */
class McpClient(
    private val port: Int,
    private val token: String,
    private val transport: HttpTransport = LoopbackTransport(),
    private val clientVersion: String = "1",
) {
    private var sessionId: String? = null
    private var protocolVersion: String? = null
    private var nextId = 1L

    // The token of the calls the current thread makes inside withToken.
    private val scope = ThreadLocal<CancelToken>()

    init {
        // A CR or LF would forge a second header.
        require(token.isNotEmpty() && token.all { it in '!'..'~' }) { "The stored token is not usable." }
    }

    /**
     * Calls tool [name] and returns its structured result. Starts a session first if there is none. Synchronized: a
     * cancelled coroutine does not stop its blocking call, so a later one could otherwise overlap it on this session.
     */
    @Synchronized
    fun callTool(name: String, arguments: JSONObject = JSONObject()): JSONObject {
        val token = scope.get() ?: CancelToken()
        // Cancelled while it waited for the lock: the call never starts.
        token.check()
        try {
            if (sessionId == null) initialize(token)
            val params = JSONObject().put("name", name).put("arguments", arguments)
            val reply =
                try {
                    request("tools/call", params, token)
                } catch (e: SessionExpiredException) {
                    // The app restarted its server with the same port and token, or the session timed out.
                    initialize(token)
                    request("tools/call", params, token)
                }
            return toolResult(name, reply)
        } catch (e: IOException) {
            // Aborting the connection makes its read fail; that is the caller's cancel, not a failure of the app.
            if (token.cancelled) throw CancellationException("The call was cancelled.").also { it.initCause(e) }
            throw e
        }
    }

    /**
     * Runs [block], whose [callTool]s on this thread stop when [token] is cancelled: the blocked request is aborted so
     * the next call need not wait for it to time out, and the call ends with a [CancellationException]. A token acts
     * only on the calls made inside its own block, never on a later call.
     */
    fun <T> withToken(token: CancelToken, block: () -> T): T {
        scope.set(token)
        try {
            return block()
        } finally {
            scope.remove()
        }
    }

    private fun initialize(token: CancelToken) {
        sessionId = null
        protocolVersion = null
        val params =
            JSONObject()
                .put("protocolVersion", PROTOCOL_VERSION)
                .put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "SQLite Explorer").put("version", clientVersion))
        val result =
            try {
                request("initialize", params, token)
            } catch (e: Exception) {
                // send() keeps the session header before the body is read: an error reply must not leave a session behind.
                sessionId = null
                throw e
            }
        protocolVersion = result.optString("protocolVersion").takeIf { it.isNotEmpty() } ?: PROTOCOL_VERSION
        if (sessionId == null) throw McpException("The app's server started no session.")
        val notification = JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized")
        try {
            send(notification, token)
        } catch (e: IOException) {
            // Without the notification the session is not ready; the next call starts the handshake again.
            sessionId = null
            throw e
        } catch (e: CancellationException) {
            // A cancel before the notification leaves the same half-made session; send() throws it before any request.
            sessionId = null
            throw e
        }
    }

    /** Sends a JSON-RPC request and returns its `result`. */
    private fun request(method: String, params: JSONObject, token: CancelToken): JSONObject {
        val id = nextId++
        val envelope = JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params)
        val reply = send(envelope, token)
        val document =
            try {
                JSONObject(reply.body)
            } catch (e: JSONException) {
                throw McpException("The app's server sent a reply that is not JSON.", e)
            }
        document.optJSONObject("error")?.let { error ->
            throw McpException(error.optString("message").ifEmpty { "The app's server reported an error." })
        }
        return document.optJSONObject("result") ?: throw McpException("The app's server sent a reply without a result.")
    }

    private fun send(envelope: JSONObject, call: CancelToken): HttpReply {
        // A cancel between two requests of the handshake finds no connection to abort, so it is caught here.
        call.check()
        val headers = LinkedHashMap<String, String>()
        headers["Authorization"] = "Bearer $token"
        sessionId?.let { headers[LoopbackTransport.SESSION_HEADER] = it }
        protocolVersion?.let { headers[PROTOCOL_HEADER] = it }
        val reply = transport.post(port, headers, envelope.toString(), call)
        when (reply.status) {
            200, 202 -> Unit
            401 -> throw TokenRejectedException()
            404 -> if (sessionId != null) throw SessionExpiredException() else throw McpException("The app's server has no MCP endpoint here.")
            else -> throw McpException("The app's server answered HTTP ${reply.status}${httpErrorDetail(reply.body).let { if (it.isBlank()) "" else ": $it" }}")
        }
        reply.sessionId?.let { sessionId = it }
        return reply
    }

    /** A JSON-RPC error's message when the body holds one, else the start of the body as sent. */
    private fun httpErrorDetail(body: String): String =
        try {
            JSONObject(body).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        } catch (e: org.json.JSONException) {
            null
        } ?: body.take(200)

    private fun toolResult(name: String, result: JSONObject): JSONObject {
        if (result.optBoolean("isError", false)) {
            throw ToolException(textOf(result).ifEmpty { "$name failed." }, result.optJSONObject("structuredContent"))
        }
        return result.optJSONObject("structuredContent")
            ?: throw McpException("$name returned no structured result: the app needs a newer Code on the Go.")
    }

    private fun textOf(result: JSONObject): String {
        val content = result.optJSONArray("content") ?: return ""
        return (0 until content.length())
            .mapNotNull { content.optJSONObject(it)?.takeIf { part -> part.optString("type") == "text" }?.optString("text") }
            .joinToString("\n")
    }

    private class SessionExpiredException : McpException("The session expired.")

    companion object {
        const val PROTOCOL_VERSION = "2025-06-18"
        const val PROTOCOL_HEADER = "MCP-Protocol-Version"
    }
}
