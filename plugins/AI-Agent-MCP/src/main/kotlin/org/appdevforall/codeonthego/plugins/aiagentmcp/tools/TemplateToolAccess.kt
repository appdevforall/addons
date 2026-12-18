package org.appdevforall.codeonthego.plugins.aiagentmcp.tools

import org.appdevforall.codeonthego.plugins.aiagentmcp.client.McpCallResult
import org.appdevforall.codeonthego.plugins.aiagentmcp.debugger.ReadOnlyTrust
import org.appdevforall.codeonthego.plugins.aiagentmcp.debugger.SqlTemplateRead
import org.appdevforall.codeonthego.plugins.aiagentmcp.settings.McpServer

/**
 * Which of an entry's tools `read_sql_template`'s functions may call (ADFA-7302). They call the app through the
 * entry's session, not through the tool list the agent sees, so the entry's switches are checked here.
 *
 * An exception, for now: the SQLite debugger entry has no user switches. Its [McpServer.enabledTools] is computed on
 * each read (`ReadOnlyTrust.enabledTools`: the core tools, plus the write tools when writes are allowed), and the tools a
 * template calls besides `query` (`integrity_check`, `suggest_indexes`, `lint_foreign_keys`) are never in it, so
 * checking it would refuse every template that uses them. While an entry's switches are not the user's, a template
 * may call the read-only tools its functions use ([SqlTemplateRead.FUNCTION_TOOLS]): every one is read-only, and
 * `query`, always on, can already read the same data. It never reaches a write tool ([ReadOnlyTrust.WRITE_TOOLS]),
 * whatever the switches say. The exception ends when the debugger entry gets switches the user chooses: then a tool
 * switched off is refused, as for any other entry.
 *
 * Today the refusal is not reached in production: `McpToolSource` runs `read_sql_template` only for a debugger entry
 * ([McpServer.automatic]), whose switches are not the user's. It is kept, and tested, so that the check is already in
 * place, and only [switchesChosen] changes, when the debugger entry gets user switches.
 */
internal object TemplateToolAccess {

    /**
     * Whether [server]'s switches are the user's. A debugger entry's ([McpServer.automatic]) are computed, not stored.
     * A debugger entry that gets user switches changes this one place.
     */
    private fun switchesChosen(server: McpServer): Boolean = !server.automatic

    /**
     * Whether a template may call [name] on [server].
     *
     * [SqlTemplateRead.VARIABLES_TOOL] always: it is `read_sql_template`'s own input, fetched before any template code
     * runs. Otherwise, with user-chosen switches, only a tool switched on; without, only a [SqlTemplateRead.FUNCTION_TOOLS]
     * tool, and never a write tool.
     */
    fun allows(server: McpServer, name: String): Boolean =
        when {
            name == SqlTemplateRead.VARIABLES_TOOL -> true
            switchesChosen(server) -> name in server.enabledTools
            else -> name in SqlTemplateRead.FUNCTION_TOOLS && name !in ReadOnlyTrust.WRITE_TOOLS
        }

    /**
     * Calls [name] on the app through [callApp] when [allows] says so; otherwise returns [refused] without contacting it.
     *
     * @param refused the failed result for a tool the template may not call, naming it and how to allow it.
     * @param callApp the call to the app.
     */
    inline fun call(
        server: McpServer,
        name: String,
        refused: () -> McpCallResult,
        callApp: () -> McpCallResult,
    ): McpCallResult = if (allows(server, name)) callApp() else refused()
}
