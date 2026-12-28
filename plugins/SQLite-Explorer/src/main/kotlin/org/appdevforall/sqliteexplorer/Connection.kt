package org.appdevforall.sqliteexplorer

import org.appdevforall.codeonthego.plugins.services.DebuggerEndpointService
import org.appdevforall.sqliteexplorer.core.Endpoint
import org.appdevforall.sqliteexplorer.core.Explorer
import org.appdevforall.sqliteexplorer.core.McpClient

/**
 * The app being explored. It outlives the screen, so reopening it keeps the connection; disabling the plugin drops it.
 * Read and written on the main thread; only [endpoints] and the [Explorer] calls run on a background thread.
 */
object Connection {
    @Volatile
    var active = true

    var endpoint: Endpoint? = null
        private set

    var explorer: Explorer? = null
        private set

    /** The open project's apps that have reported a debugger. Blocks: never on the main thread. */
    fun endpoints(): List<Endpoint> {
        check(active) { "SQLite Explorer is disabled. Enable it in the Plugin Manager." }
        val context = SqliteExplorerPlugin.context ?: throw IllegalStateException("SQLite Explorer is not loaded.")
        val service =
            try {
                context.services.get(DebuggerEndpointService::class.java)
            } catch (e: LinkageError) {
                // A Code on the Go before ADFA-7139 has no such class; an Error, so it must not escape as one.
                null
            } ?: throw IllegalStateException(TOO_OLD)
        val endpoints =
            try {
                service.endpoints
            } catch (e: java.util.concurrent.CancellationException) {
                // The same class as a coroutine's cancellation, which load() rethrows silently: the user would be left
                // with a spinner. The service throws it when the plugin is disabled or its read is cancelled.
                throw IllegalStateException("Code on the Go stopped the read: SQLite Explorer was disabled, or the read was cancelled. Try again.", e)
            }
        return endpoints.map { Endpoint(it.applicationId, it.port, it.token, it.updatedAtMillis) }
    }

    fun use(endpoint: Endpoint) {
        // A lookup that finished after the plugin was disabled must not connect again.
        check(active) { "SQLite Explorer is disabled. Enable it in the Plugin Manager." }
        this.endpoint = endpoint
        explorer = Explorer(McpClient(endpoint.port, endpoint.token))
    }

    private const val TOO_OLD =
        "This Code on the Go is too old for SQLite Explorer: it cannot tell the plugin where the app's database debugger is. Update Code on the Go."

    fun forget() {
        endpoint = null
        explorer = null
    }
}

