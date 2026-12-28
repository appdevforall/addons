package org.appdevforall.sqliteexplorer.core

import java.net.SocketTimeoutException

/** What to tell the user when something fails, and whether reconnecting can help. */
class Problem(val message: String, val reconnect: Boolean)

object Problems {
    const val NO_PROJECT_OR_APP =
        "No app of the open project has reported a database debugger. Open the project in the editor, then build and run " +
            "its debug build. The debugger is added when the project's gradle.properties has cogo.sqliteDebugger=true."

    /** Code on the Go still lists the last run of each of [apps], with a port and token that no longer work. */
    fun stale(apps: List<String>) =
        "Code on the Go still lists the last run of ${apps.joinToString(", ")}, which no longer " +
            "${if (apps.size > 1) "answer" else "answers"} on that port and token. Use Launch app in Code on the Go, then try again."

    /** Android freezes a cached app: every thread stops, so its debugger cannot answer until the app is in front again. */
    const val FROZEN_HINT =
        "If this takes long, the app may be frozen in the background. Bring it to the front (use Launch app in Code on the Go), " +
            "and Explorer will continue."

    /** The ending of the timeout message: the call has failed, so the user retries rather than waits. */
    const val FROZEN_TIMEOUT_ENDING =
        "The app may be frozen in the background: bring it to the front (use Launch app in Code on the Go), then try again."

    /** How long a call waits before the loading text adds [FROZEN_HINT]. */
    const val FROZEN_HINT_DELAY_MS = 5_000L

    /** The loading text for [what] after [waitedMs] of waiting. */
    fun waiting(what: String, waitedMs: Long): String = if (waitedMs >= FROZEN_HINT_DELAY_MS) "$what\n$FROZEN_HINT" else what

    fun describe(e: Throwable): Problem =
        when (e) {
            is UnreachableException ->
                Problem("The app is not running, or it restarted. Start the app's debug build, then reconnect.", reconnect = true)
            is TokenRejectedException ->
                Problem("The app restarted and has a new token. Reconnect to read it from Code on the Go.", reconnect = true)
            is SocketTimeoutException ->
                Problem(
                    "The app did not answer in time. It may be paused in a debugger, or the query may be too slow. $FROZEN_TIMEOUT_ENDING",
                    reconnect = true,
                )
            is UnsupportedServerException -> Problem(e.message.orEmpty(), reconnect = false)
            // A SQL error or a refused statement: the server's own message says what was wrong, plus why for the two
            // refusals that come from the debugger rather than the SQL.
            is ToolException -> Problem(explainToolError(e.message.orEmpty()), reconnect = false)
            is McpException -> Problem(e.message.orEmpty(), reconnect = true)
            is SecurityException ->
                Problem("SQLite Explorer lacks the debugger.endpoints permission. Reinstall the plugin.", reconnect = false)
            // The plugin is disabled, not loaded, or Code on the Go is too old: reconnecting runs the same lookup and
            // fails the same way. A cancelled read is retried with the Connect button, which stays on the page.
            is IllegalStateException -> Problem(e.message ?: e.javaClass.simpleName, reconnect = false)
            else -> Problem(e.message ?: e.javaClass.simpleName, reconnect = true)
        }

    const val READ_ONLY_HINT = "SQLite Explorer only reads: the app's database debugger refuses statements that change data."
    const val APP_FUNCTION_HINT =
        "Functions the app adds to its own connections, such as stored JavaScript functions, do not exist in the debugger's connections."
    const val INTEGRITY_APP_FUNCTION_HINT =
        "$APP_FUNCTION_HINT A CHECK constraint or a NOT NULL virtual generated column that calls one makes both integrity checks fail " +
            "this way, so they can't run on this database. An index that calls one fails only the full check: the quick check still runs."

    private fun explainToolError(message: String): String =
        when {
            message.contains("not authorized", ignoreCase = true) -> "$message\n\n$READ_ONLY_HINT"
            message.contains("no such function", ignoreCase = true) -> "$message\n\n$APP_FUNCTION_HINT"
            // The integrity checks report an app function this way (the debugger's README).
            message.contains("unknown function", ignoreCase = true) -> "$message\n\n$INTEGRITY_APP_FUNCTION_HINT"
            else -> message
        }
}
