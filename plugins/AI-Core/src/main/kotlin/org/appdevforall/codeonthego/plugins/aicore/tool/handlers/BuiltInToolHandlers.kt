package org.appdevforall.codeonthego.plugins.aicore.tool.handlers

import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolHandler
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolOutputBudget
import org.appdevforall.codeonthego.plugins.aicore.tool.sources.FindToolsHandler
import org.appdevforall.codeonthego.plugins.services.LogSource

/**
 * The agent's own tool catalogue, in one place rather than inline in the chat: what the agent can
 * do is not a view model's business, and the test that checks every built-in declares its own
 * approval has to read the same list the chat registers, not a copy of it.
 */
object BuiltInToolHandlers {

    /**
     * Builds one handler per built-in tool, the web tools included.
     * @param context the plugin context each handler works through.
     * @param webSearch runs one web search through the active backend.
     * @param budget the per-result cap the agent loop applies, which paged and windowed reads fit.
     * @return the handlers, read-only tools first.
     */
    fun create(
        context: PluginContext,
        webSearch: suspend (String) -> ToolResult = { ToolResult.failure("Web search is unavailable") },
        budget: ToolOutputBudget = ToolOutputBudget.DEFAULT,
    ): List<ToolHandler> = listOf(
        // Read-only tools
        ReadFileHandler(context, budget),
        ListFilesHandler(context),
        SearchProjectHandler(context),
        OpenFileHandler(context),
        ReadBuildOutputHandler(context, budget),
    ) + (if (hostHasLogApi()) LogToolHandlers.create(context, budget) else emptyList()) + listOf(
        // Write tools
        CreateFileHandler(context),
        UpdateFileHandler(context),
        EditFileHandler(context),
        AddDependencyHandler(context),
        // Build tools
        RunAppHandler(context, hasLogTools = hostHasLogApi()),
        GradleSyncHandler(context),
    ) + (if (hostHasGradleTaskApi()) listOf(RunGradleTaskHandler(context, budget)) else emptyList()) +
        (if (hostHasTaskListApi()) listOf(ListGradleTasksHandler(context, budget)) else emptyList()) +
        (if (hostHasQuickBuildApi()) listOf(QuickBuildHandler(context, budget)) else emptyList()) +
        (if (hostHasTerminalService(context)) StartedCommands().let { started ->
            listOf(
                RunShellCommandHandler(context, started, budget),
                ReadTerminalCommandHandler(context, budget),
                StopTerminalCommandHandler(context, started, budget),
            )
        } else emptyList()) +
        listOf(
        // Template tool
        GenerateFromTemplateHandler(context),
        // Web tools
        WebSearchHandler(webSearch),
        FetchUrlHandler(),
        // Looks up contributed tools; AgentTools offers it only in the compact set, over the real list
        FindToolsHandler(),
    )

    // A string, not a class literal: hosts before ADFA-6267 lack the class, and the literal would throw.
    private fun hostHasLogApi(): Boolean =
        runCatching { Class.forName("org.appdevforall.codeonthego.plugins.services.IdeLogService") }.isSuccess

    // Same reason: a 26.41 host from before ADFA-6373 lacks executeTasks(tasks, arguments).
    private fun hostHasGradleTaskApi(): Boolean =
        runCatching { Class.forName("org.appdevforall.codeonthego.plugins.services.GradleTaskResult") }.isSuccess

    // Same reason: a host from before IdeBuildService.getTasks lacks the class, and the call would throw.
    private fun hostHasTaskListApi(): Boolean =
        runCatching { Class.forName("org.appdevforall.codeonthego.plugins.services.GradleTaskInfo") }.isSuccess

    // Same reason: a host from before ADFA-6493 lacks IdeBuildService.startQuickBuild, and the call would throw.
    private fun hostHasQuickBuildApi(): Boolean =
        runCatching { Class.forName("org.appdevforall.codeonthego.plugins.services.QuickBuildResult") }.isSuccess

    // Same reason for the string; a host can also ship the class (ADFA-6385) without registering it.
    private fun hostHasTerminalService(context: PluginContext): Boolean =
        runCatching {
            context.services.get(Class.forName("org.appdevforall.codeonthego.plugins.services.IdeTerminalService")) != null
        }.getOrDefault(false)
}

/** The log tools, kept apart so [LogSource] is only touched on a host that has it. */
private object LogToolHandlers {
    fun create(context: PluginContext, budget: ToolOutputBudget): List<ToolHandler> = listOf(
        ReadLogsHandler(context, LogSource.APP, budget),
        ReadLogsHandler(context, LogSource.IDE, budget),
    )
}
