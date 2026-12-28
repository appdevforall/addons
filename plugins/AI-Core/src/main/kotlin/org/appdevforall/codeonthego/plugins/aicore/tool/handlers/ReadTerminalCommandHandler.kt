package org.appdevforall.codeonthego.plugins.aicore.tool.handlers

import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolOutputBudget
import org.appdevforall.codeonthego.plugins.services.IdeTerminalService
import org.appdevforall.codeonthego.plugins.services.TerminalCommandResult

/**
 * Handler for checking on a command [RunShellCommandHandler] left running, such as a dev server:
 * whether it still runs, its exit code once it stopped, and its latest output. The host only reads
 * the agent's own commands, never the user's.
 */
class ReadTerminalCommandHandler(
    pluginContext: PluginContext,
    budget: ToolOutputBudget = ToolOutputBudget.DEFAULT,
) : TerminalCommandHandler(pluginContext, TOOL_NAME, budget) {

    // Reads output of a command the user already approved; changes nothing.
    override val requiresApproval = false

    override suspend fun callHost(terminal: IdeTerminalService, commandId: String) =
        terminal.readCommand(commandId)

    override fun running(commandId: String, running: TerminalCommandResult.Running) = ToolResult.success(
        message = "Command \"$commandId\" is still running in Terminal session \"${running.sessionName}\"",
        data = TerminalOutput.tailOf(running.output, budget.dataChars())
    )

    // Any exit code succeeds, as in RunShellCommandHandler: the model reads what the code means.
    override fun completed(commandId: String, completed: TerminalCommandResult.Completed) = ToolResult.success(
        message = "Command \"$commandId\" ${TerminalOutput.exitOf(completed.exitCode)}",
        data = TerminalOutput.tailOf(completed.output, budget.dataChars())
    )

    companion object {
        const val TOOL_NAME = "read_terminal_command"
    }
}
