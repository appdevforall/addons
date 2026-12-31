package org.appdevforall.codeonthego.plugins.aicore.prompt

import org.appdevforall.codeonthego.plugins.ai.prompt.PromptConfigProvider
import org.appdevforall.codeonthego.plugins.ai.prompt.PromptTemplateEngine
import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.AgentPromptConfig
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolCall
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolOutputBudget
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolResultsFormatter
import org.appdevforall.codeonthego.plugins.aicore.tool.web.WebAccess

/**
 * The turn after each tool batch: the results in `<tool_response>` envelopes, then what to do next,
 * worded by `agent_loop.yml` and arranged by `layout.tool_results`. The envelope stays in code,
 * since chat-tuned models are trained on the tag; handed bare prose they re-issue the call.
 *
 * @param config supplies the cached prompt config.
 * @param terminalTool the name of the tool that ends a run by answering the user.
 * @param budget each result's cap, so a big output does not blow a local model's context. The
 *   handlers that page or window their output fit it first; the cut here is the backstop.
 */
class ToolResultsPrompt(
    private val config: PromptConfigProvider<AgentPromptConfig>,
    private val terminalTool: String,
    private val budget: ToolOutputBudget = ToolOutputBudget.DEFAULT,
) : ToolResultsFormatter {

    override suspend fun format(calls: List<ToolCall>, results: List<ToolResult>): List<String> =
        renderEach(config.config(), terminalTool, budget.chars(), calls, results)

    /** The result of a natively reported call to [tool] that did not run. */
    suspend fun notRun(tool: String): String = renderNotRun(config.config(), terminalTool, tool)

    /** The turn sent after a reply that ran tools and ended without the terminal tool. */
    suspend fun unfinished(): String = renderUnfinished(config.config(), terminalTool)

    /** The turn sent after a reply that tried to finish while a failed file change was not redone. */
    suspend fun unappliedWrite(): String = renderUnappliedWrite(config.config(), terminalTool)

    /** The turn sent after a reply that re-issued the batch that had just succeeded. */
    suspend fun repeatedAfterSuccess(): String = renderRepeatedAfterSuccess(config.config(), terminalTool)

    /** The model's own call in words for a native reply that called [calls]: its turn, or what follows its prose. */
    suspend fun bareCall(calls: List<ToolCall>): String = renderBareCall(config.config(), calls)

    /** The turn sent after a reply that answered before calling [tool], which the run had to call first. */
    suspend fun requiredTool(tool: String): String = renderRequiredTool(config.config(), terminalTool, tool)

    /**
     * The contributed tools chosen for one message, as the block appended to it.
     *
     * @param tools their lines; see `ToolPicker.lines`.
     * @return the block, or empty when [tools] is.
     */
    suspend fun requestTools(tools: String): String =
        if (tools.isEmpty()) "" else "\n\n" + renderRequestTools(config.config(), terminalTool, tools)

    companion object {
        /**
         * A search report's or fetched page's cap: the default budget cut a report before its Sources
         * list, and a page before anything past its navigation.
         */
        const val WEB_SEARCH_CHAR_LIMIT = 12000

        /** The tools whose result needs more than [DEFAULT_CHAR_LIMIT], with the least each needs. */
        private val MIN_CHAR_LIMITS = mapOf(
            WebAccess.WEB_SEARCH_TOOL to WEB_SEARCH_CHAR_LIMIT,
            WebAccess.FETCH_URL_TOOL to WEB_SEARCH_CHAR_LIMIT,
        )

        /**
         * Renders one batch's turn: [renderEach] joined by blank lines. Pure and thread-safe.
         *
         * @return the turn to add to the transcript.
         */
        fun render(
            config: AgentPromptConfig,
            terminalTool: String,
            charLimit: Int,
            calls: List<ToolCall>,
            results: List<ToolResult>,
        ): String = renderEach(config, terminalTool, charLimit, calls, results).joinToString("\n\n")

        /**
         * Renders one body per result, each in its `<tool_response>` envelope; the last also carries
         * `layout.tool_results`' guidance for the whole batch. Joined by blank lines they are exactly
         * the one turn a backend without native results is sent. Pure and thread-safe.
         *
         * @param config the loaded prompt config.
         * @param terminalTool the name of the tool that ends a run by answering the user.
         * @param charLimit each result's cap; a tool in [MIN_CHAR_LIMITS] gets at least its own.
         * @param calls the tool calls that ran.
         * @param results their results, positionally aligned with [calls].
         * @return one body per result; a single guidance-only body for an empty batch.
         */
        fun renderEach(
            config: AgentPromptConfig,
            terminalTool: String,
            charLimit: Int,
            calls: List<ToolCall>,
            results: List<ToolResult>,
        ): List<String> {
            val envelopes = results.mapIndexed { index, result ->
                val name = calls.getOrNull(index)?.name ?: "tool"
                val limit = maxOf(charLimit, MIN_CHAR_LIMITS[name] ?: 0)
                envelope(name, truncate(config, terminalTool, body(config, terminalTool, result), limit))
            }
            val allSucceeded = results.isNotEmpty() && results.all { it.success }
            val last = PromptTemplateEngine.render(
                config.layout.toolResults,
                PromptVariables.toolResults(
                    config,
                    terminalTool,
                    envelopes.lastOrNull()?.let { it + "\n\n" }.orEmpty(),
                    allSucceeded,
                ),
            )
            return envelopes.dropLast(1) + last
        }

        private fun envelope(name: String, body: String) = "<tool_response>\n[$name] $body\n</tool_response>"

        /**
         * Renders the result of a natively reported call to [tool] that did not run.
         *
         * @param config the loaded prompt config.
         * @param terminalTool the name of the tool that ends a run by answering the user.
         * @param tool the call's tool.
         * @return the result body, in its `<tool_response>` envelope.
         */
        fun renderNotRun(config: AgentPromptConfig, terminalTool: String, tool: String): String =
            envelope(
                tool,
                PromptTemplateEngine.render(
                    config.agentLoop.notRun,
                    mapOf(PromptVariables.TERMINAL_TOOL to terminalTool, PromptVariables.TOOL to tool),
                ),
            )

        /**
         * Renders the turn that asks a run which ended without the terminal tool to finish it.
         *
         * @param config the loaded prompt config.
         * @param terminalTool the name of the tool that ends a run by answering the user.
         * @return the turn to add to the transcript.
         */
        fun renderUnfinished(config: AgentPromptConfig, terminalTool: String): String =
            PromptTemplateEngine.render(
                config.agentLoop.unfinished,
                mapOf(PromptVariables.TERMINAL_TOOL to terminalTool),
            )

        /**
         * Renders the turn that tells a run its last attempt to change a file failed.
         *
         * @param config the loaded prompt config.
         * @param terminalTool the name of the tool that ends a run by answering the user.
         * @return the turn to add to the transcript.
         */
        fun renderUnappliedWrite(config: AgentPromptConfig, terminalTool: String): String =
            PromptTemplateEngine.render(
                config.agentLoop.unappliedWrite,
                mapOf(PromptVariables.TERMINAL_TOOL to terminalTool),
            )

        /**
         * Renders the turn that asks a run which repeated a successful batch to answer instead.
         *
         * @param config the loaded prompt config.
         * @param terminalTool the name of the tool that ends a run by answering the user.
         * @return the turn to add to the transcript.
         */
        fun renderRepeatedAfterSuccess(config: AgentPromptConfig, terminalTool: String): String =
            PromptTemplateEngine.render(
                config.agentLoop.repeatedAfterSuccess,
                mapOf(PromptVariables.TERMINAL_TOOL to terminalTool),
            )

        /**
         * Renders the turn that asks a run which answered too early to call [tool] first.
         *
         * @param config the loaded prompt config.
         * @param terminalTool the name of the tool that ends a run by answering the user.
         * @param tool the tool the run had to call before answering.
         * @return the turn to add to the transcript.
         */
        fun renderRequiredTool(config: AgentPromptConfig, terminalTool: String, tool: String): String =
            PromptTemplateEngine.render(
                config.agentLoop.requiredTool,
                mapOf(PromptVariables.TERMINAL_TOOL to terminalTool, PromptVariables.TOOL to tool),
            )

        /**
         * Renders the tools chosen for one message.
         *
         * @param config the loaded prompt config.
         * @param terminalTool the name of the tool that ends a run by answering the user.
         * @param tools the tools' lines, inserted verbatim.
         * @return the text to append to the message.
         */
        fun renderRequestTools(config: AgentPromptConfig, terminalTool: String, tools: String): String =
            PromptTemplateEngine.render(
                config.agentLoop.requestTools,
                mapOf(PromptVariables.TERMINAL_TOOL to terminalTool, PromptVariables.TOOL_LINES to tools),
            )

        /**
         * Renders the call text of a native reply that called [calls]: each call by name, with its
         * arguments as `key=value`, each value on one line and cut to [BARE_CALL_VALUE_CHARS] characters
         * (by code point), since a file's content can be long. Past [BARE_CALL_MAX_CALLS] calls, or
         * [BARE_CALL_MAX_ARGS] arguments in one call, the rest is counted instead of listed.
         *
         * @param config the loaded prompt config.
         * @param calls the reply's calls, the terminal tool's left out.
         * @return the text to add to the transcript as the model's own turn, after any prose it wrote.
         */
        fun renderBareCall(config: AgentPromptConfig, calls: List<ToolCall>): String {
            val listed = calls.take(BARE_CALL_MAX_CALLS).map { describe(it) }
            val more = calls.size - listed.size
            val text = if (more > 0) (listed + "and $more more").joinToString("; ") else listed.joinToString("; ")
            return PromptTemplateEngine.render(config.agentLoop.bareCall, mapOf(PromptVariables.CALLS to text))
        }

        private fun describe(call: ToolCall): String {
            if (call.args.isEmpty()) return call.name
            val listed = call.args.entries.take(BARE_CALL_MAX_ARGS).map { (key, value) ->
                "$key=${oneShortLine(value.toString())}"
            }
            val more = call.args.size - listed.size
            return call.name + " with " + (if (more > 0) listed + "and $more more" else listed).joinToString(", ")
        }

        private fun oneShortLine(value: String): String {
            val line = value.replace(WHITESPACE, " ").trim()
            if (line.codePointCount(0, line.length) <= BARE_CALL_VALUE_CHARS) return line
            return line.substring(0, line.offsetByCodePoints(0, BARE_CALL_VALUE_CHARS)) + "..."
        }

        private val WHITESPACE = Regex("\\s+")

        /** The most characters of one argument value a bare call's turn keeps. */
        private const val BARE_CALL_VALUE_CHARS = 60

        /** The most calls one bare call's turn lists; the rest are counted. */
        private const val BARE_CALL_MAX_CALLS = 10

        /** The most arguments of one call a bare call's turn lists; the rest are counted. */
        private const val BARE_CALL_MAX_ARGS = 10

        /**
         * Renders every turn this class words, reaching each text and section, to catch a name typo.
         *
         * @param config the loaded prompt config.
         * @return one message per distinct failure; empty when every batch renders.
         */
        fun problems(config: AgentPromptConfig): List<String> {
            val renders: List<() -> String> = CHECK_BATCHES.map { (calls, results) ->
                { render(config, CHECK_TERMINAL_TOOL, CHECK_CHAR_LIMIT, calls, results) }
            } + { renderUnfinished(config, CHECK_TERMINAL_TOOL) } +
                { renderUnappliedWrite(config, CHECK_TERMINAL_TOOL) } +
                { renderRepeatedAfterSuccess(config, CHECK_TERMINAL_TOOL) } +
                { renderRequiredTool(config, CHECK_TERMINAL_TOOL, CHECK_REQUIRED_TOOL) } +
                { renderRequestTools(config, CHECK_TERMINAL_TOOL, CHECK_REQUIRED_TOOL) } +
                { renderNotRun(config, CHECK_TERMINAL_TOOL, CHECK_REQUIRED_TOOL) } +
                { renderBareCall(config, CHECK_BATCHES.first().first) }
            return renders.mapNotNull { check ->
                try {
                    check()
                    null
                } catch (e: IllegalArgumentException) {
                    e.message
                }
            }.distinct()
        }

        /** The result's own text: its message, then its data or, for a failure, its details. */
        private fun body(config: AgentPromptConfig, terminalTool: String, result: ToolResult): String {
            val content = buildString {
                append(result.message)
                val extra = if (result.success) result.data else result.error_details
                extra?.takeIf { it.isNotBlank() }?.let { append("\n").append(it) }
            }
            if (result.success) return content
            val values = mapOf(
                PromptVariables.TERMINAL_TOOL to terminalTool,
                PromptVariables.MESSAGE to content,
            )
            return PromptTemplateEngine.render(config.agentLoop.failed, values)
        }

        private fun truncate(
            config: AgentPromptConfig,
            terminalTool: String,
            text: String,
            limit: Int,
        ): String {
            if (text.length <= limit) return text
            val kept = keptLines(text, limit)
            val values = mapOf(
                PromptVariables.TERMINAL_TOOL to terminalTool,
                PromptVariables.KEPT to kept,
                PromptVariables.COUNT to (text.length - kept.length).toString(),
            )
            return PromptTemplateEngine.render(config.agentLoop.truncated, values)
        }

        /**
         * The first [limit] characters of [text], back to its last line break unless that gives up
         * more than half: a long single line keeps its start rather than shrinking to the message.
         */
        private fun keptLines(text: String, limit: Int): String {
            val head = text.take(limit)
            val lineEnd = head.lastIndexOf('\n')
            return if (lineEnd >= limit / 2) head.substring(0, lineEnd).removeSuffix("\r") else head
        }

        private const val CHECK_TERMINAL_TOOL = "respond"
        private const val CHECK_REQUIRED_TOOL = "web_search"

        /** Small enough that the check batches' results are truncated too. */
        private const val CHECK_CHAR_LIMIT = 8

        /** A mixed batch of two, so a list section is reached twice; and one that succeeds. */
        private val CHECK_BATCHES: List<Pair<List<ToolCall>, List<ToolResult>>> = listOf(
            listOf(ToolCall("read_file", emptyMap()), ToolCall("open_file", emptyMap())) to listOf(
                ToolResult.success("read", "x".repeat(20)),
                ToolResult.failure("not found", "detail"),
            ),
            listOf(ToolCall("open_file", emptyMap())) to listOf(ToolResult.success("opened")),
        )
    }
}
