package org.appdevforall.codeonthego.plugins.aicore.prompt

import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.AgentPromptConfig
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.shippedConfig
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.shippedWith
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolCall
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolOutputBudget
import org.appdevforall.codeonthego.plugins.aicore.tool.handlers.ReadTerminalCommandHandler
import org.appdevforall.codeonthego.plugins.aicore.tool.handlers.RunShellCommandHandler
import org.appdevforall.codeonthego.plugins.aicore.tool.handlers.StopTerminalCommandHandler
import org.appdevforall.codeonthego.plugins.services.TerminalCommandResult
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ToolResultsPrompt], the turn after each tool batch: worded by `agent_loop.yml`,
 * so what the agent is told between steps changes with no code change.
 */
class ToolResultsPromptTest {

    private val openFile = listOf(ToolCall("open_file", emptyMap()))

    @Test
    fun givenTheShippedConfig_whenChecked_thenEveryBatchRenders() {
        assertEquals(emptyList<String>(), ToolResultsPrompt.problems(shippedConfig))
    }

    @Test
    fun givenASuccessfulBatch_whenRendering_thenTheResultIsEnvelopedAndTheModelStopsOnlyWhenDone() {
        val turn = render(openFile, listOf(ToolResult.success("Opened file in editor", ".gitignore")))

        assertEquals(
            "<tool_response>\n[open_file] Opened file in editor\n.gitignore\n</tool_response>\n\n" +
                "Treat the tool result(s) above as fact: report only what they actually say, and never " +
                "invent, assume, or contradict them. Where a result names a replacement, a removal or a " +
                "newer version, it overrides what you remember — in your prose and in every line of code " +
                "and every dependency you write — and an API a result calls deprecated or removed never " +
                "appears in your code. The parts of the request no tool covers — " +
                "explanation, design, code — you still write from your own knowledge. The action " +
                "succeeded. If that was the whole request, you are DONE — reply with the \"respond\" " +
                "tool briefly confirming what happened. If parts of the request are still undone, do " +
                "the next one now: call its tool, or write that part of the answer yourself. Never " +
                "reply only to say what you will do next, and do not call a tool for a step the user " +
                "did not ask for.",
            turn,
        )
    }

    @Test
    fun givenAFailedBatch_whenRendering_thenTheFailureIsMarkedAndTheNextToolCueIsOpenEnded() {
        val turn = render(openFile, listOf(ToolResult.failure("File not found", "does not exist")))

        assertTrue(turn.startsWith("<tool_response>\n[open_file] FAILED: File not found\ndoes not exist\n"))
        assertTrue(turn.endsWith("If the task is complete, give the user your final answer. Otherwise, call the next tool."))
        assertFalse(turn.contains("you are DONE"))
    }

    @Test
    fun givenAMixedBatch_whenRendering_thenTheSuccessCueIsNotGiven() {
        // One failure left unaddressed means the task is not done, however many others succeeded.
        val calls = listOf(ToolCall("read_file", emptyMap()), ToolCall("open_file", emptyMap()))

        val turn = render(calls, listOf(ToolResult.success("read"), ToolResult.failure("nope")))

        assertTrue(turn.contains("[read_file] read\n</tool_response>\n\n<tool_response>\n[open_file] FAILED: nope"))
        assertTrue(turn.endsWith("call the next tool."))
    }

    @Test
    fun givenALongResult_whenRendering_thenItIsCutAndTheCutIsStated() {
        val turn = ToolResultsPrompt.render(
            shippedConfig, "respond", 5, openFile, listOf(ToolResult.success("0123456789")),
        )

        assertTrue(turn.startsWith("<tool_response>\n[open_file] 01234\n…[truncated 5 chars]\n</tool_response>"))
    }

    @Test
    fun givenALongCrlfResult_whenRendering_thenTheCutDropsTheCarriageReturnWithItsLine() {
        val turn = ToolResultsPrompt.render(
            shippedConfig, "respond", 14, openFile, listOf(ToolResult.success("line1\r\nline2\r\nline3")),
        )

        assertTrue(turn, turn.contains("[open_file] line1\r\nline2\n…[truncated"))
    }

    @Test
    fun givenToolOutputThatLooksLikeATag_whenRendering_thenItReachesTheModelVerbatim() {
        // A file's contents are data: a `{{X}}` in them must not be read as a template tag.
        val turn = render(openFile, listOf(ToolResult.failure("{{KEPT}} {{#X}}")))

        assertTrue(turn.contains("FAILED: {{KEPT}} {{#X}}"))
    }

    @Test
    fun givenARenamedTerminalTool_whenRendering_thenTheSuccessCueNamesIt() {
        // The shipped text used to hardcode "respond", teaching a tool a renamed run lacks.
        val turn = ToolResultsPrompt.render(
            shippedConfig, "answer", 4000, openFile, listOf(ToolResult.success("ok")),
        )

        assertTrue(turn.contains("reply with the \"answer\" tool"))
    }

    @Test
    fun givenNewWordingInAgentLoopYml_whenRendering_thenItIsSentWithNoCodeChange() {
        val config = shippedWith("agent_loop.yml") {
            it.replace("failed: \"FAILED: {{MESSAGE}}\"", "failed: \"ERROR — {{MESSAGE}}\"")
                .replace(Regex("  after_failure: [^\n]*"), "  after_failure: Intenta con otra herramienta.")
        }

        val turn = render(openFile, listOf(ToolResult.failure("nope")), config)

        assertTrue(turn.contains("[open_file] ERROR — nope\n"))
        assertTrue(turn.endsWith("Intenta con otra herramienta."))
    }

    @Test
    fun givenATypoInAgentLoopYml_whenChecked_thenItIsReportedByItsFileAndPath() {
        val config = shippedWith("agent_loop.yml") { it.replace("{{COUNT}}", "{{CUONT}}") }

        val problems = ToolResultsPrompt.problems(config)

        assertEquals(listOf("agent_loop.yml: agent_loop.truncated: unknown name {{CUONT}}"), problems)
    }

    @Test
    fun givenAProvider_whenFormatting_thenTheCachedConfigIsWhatWordsTheTurn() {
        val prompt = ToolResultsPrompt({ shippedConfig }, "respond")

        val turn = runBlocking { prompt.format(openFile, listOf(ToolResult.success("ok"))) }

        assertEquals(render(openFile, listOf(ToolResult.success("ok"))), turn.joinToString("\n\n"))
    }

    private fun render(
        calls: List<ToolCall>,
        results: List<ToolResult>,
        config: AgentPromptConfig = shippedConfig,
    ): String = ToolResultsPrompt.render(config, "respond", ToolOutputBudget.DEFAULT_CHARS, calls, results)

    @Test
    fun givenTheShippedConfig_whenRenderingTheUnfinishedTurn_thenItNamesTheTerminalTool() {
        val turn = ToolResultsPrompt.renderUnfinished(shippedConfig, "answer")

        assertTrue(turn.contains("call the \"answer\" tool"))
        assertFalse(turn.contains("{{"))
    }

    @Test
    fun givenTheShippedConfig_whenRenderingTheRequiredToolTurn_thenItNamesTheToolAndNoTemplateIsLeft() {
        val turn = ToolResultsPrompt.renderRequiredTool(shippedConfig, "respond", "web_search")

        assertTrue(turn.contains("did not call \"web_search\""))
        assertTrue(turn.contains("Call \"web_search\" now"))
        assertFalse(turn.contains("{{"))
    }

    @Test
    fun givenASearchReportPastTheDefaultCap_whenRendering_thenItsSourcesAreNotCut() {
        val report = "x".repeat(ToolOutputBudget.DEFAULT_CHARS) + "\n\nSources:\n- https://ktor.io/docs"

        val turn = render(listOf(ToolCall("web_search", emptyMap())), listOf(ToolResult.success("Searched", report)))

        assertTrue(turn.contains("- https://ktor.io/docs\n</tool_response>"))
    }

    @Test
    fun givenAFetchedPagePastTheDefaultCap_whenRendering_thenItIsNotCut() {
        val page = "x".repeat(ToolOutputBudget.DEFAULT_CHARS) + "END"

        val turn = render(listOf(ToolCall("fetch_url", emptyMap())), listOf(ToolResult.success("Fetched", page)))

        assertTrue(turn.contains("END\n</tool_response>"))
    }

    @Test
    fun givenAProjectResultPastTheDefaultCap_whenRendering_thenItIsStillCut() {
        val turn = render(openFile, listOf(ToolResult.success("x".repeat(ToolOutputBudget.DEFAULT_CHARS + 10))))

        assertTrue(turn.contains("[truncated"))
    }

    @Test
    fun givenAStillRunningCommandWithFullOutput_whenRendering_thenItsLatestOutputIsNotCut() {
        val output = "x".repeat(ToolOutputBudget.DEFAULT_CHARS * 2) + "listening on 3000"
        val result = RunShellCommandHandler.resultFor(
            TerminalCommandResult.Running("cmd-1", "AI Core 1", output), ToolOutputBudget.DEFAULT.dataChars()
        )

        val turn = render(listOf(ToolCall(RunShellCommandHandler.TOOL_NAME, emptyMap())), listOf(result))

        assertTrue(turn.contains("listening on 3000\n</tool_response>"))
    }

    @Test
    fun givenANonZeroExitWithFullOutput_whenRendering_thenTheErrorAtTheEndIsNotCut() {
        val output = "x".repeat(ToolOutputBudget.DEFAULT_CHARS * 2) + "error: no such file"
        val result = RunShellCommandHandler.resultFor(TerminalCommandResult.Completed(1, output), ToolOutputBudget.DEFAULT.dataChars())

        val turn = render(listOf(ToolCall(RunShellCommandHandler.TOOL_NAME, emptyMap())), listOf(result))

        assertTrue(turn.contains("error: no such file"))
        assertFalse(turn.contains("…[truncated"))
    }

    @Test
    fun givenACommandReadWithFullOutput_whenRendering_thenItsLatestOutputIsNotCut() {
        val output = "x".repeat(ToolOutputBudget.DEFAULT_CHARS * 2) + "GET / 200"
        val result = ReadTerminalCommandHandler(mockk(relaxed = true)).resultFor("cmd-1", TerminalCommandResult.Running("cmd-1", "AI Core 1", output))

        val turn = render(listOf(ToolCall(ReadTerminalCommandHandler.TOOL_NAME, emptyMap())), listOf(result))

        assertTrue(turn.contains("GET / 200\n</tool_response>"))
    }

    @Test
    fun givenAStopThatLeftTheCommandRunning_whenRendering_thenItsLatestOutputIsNotCut() {
        val output = "x".repeat(ToolOutputBudget.DEFAULT_CHARS * 2) + "still pinging"
        val result = StopTerminalCommandHandler(mockk(relaxed = true)).resultFor("cmd-1", TerminalCommandResult.Running("cmd-1", "AI Core 1", output))

        val turn = render(listOf(ToolCall(StopTerminalCommandHandler.TOOL_NAME, emptyMap())), listOf(result))

        assertTrue(turn.contains("still pinging\n</tool_response>"))
    }

    @Test
    fun givenABareNativeReply_whenWorded_thenEachCallAndItsArgumentsArePlainWordsNotAnEnvelope() {
        val text =
            ToolResultsPrompt.renderBareCall(
                shippedConfig,
                listOf(
                    ToolCall("db_p2check_read_sql_template", mapOf("template" to "sqlite/example.sql.peb")),
                    ToolCall("list_files", emptyMap()),
                ),
            )

        assertEquals("Calling db_p2check_read_sql_template with template=sqlite/example.sql.peb; list_files.", text)
        assertFalse(text.contains("<tool_call>"))
    }

    @Test
    fun givenABareCallWithALongArgument_whenWorded_thenTheValueIsCutToOneShortLine() {
        val text =
            ToolResultsPrompt.renderBareCall(
                shippedConfig,
                listOf(ToolCall("create_file", mapOf("path" to "A.kt", "content" to "line\n".repeat(100)))),
            )

        assertTrue(text, text.startsWith("Calling create_file with path=A.kt, content=line line "))
        assertFalse(text.contains("\n"))
        assertTrue(text, text.length < 140)
    }

    @Test
    fun givenMoreCallsThanTheLimit_whenWorded_thenTheRestAreCounted() {
        val calls = (1..13).map { ToolCall("tool$it", emptyMap()) }

        val text = ToolResultsPrompt.renderBareCall(shippedConfig, calls)

        assertEquals("Calling " + (1..10).joinToString("; ") { "tool$it" } + "; and 3 more.", text)
    }

    @Test
    fun givenMoreArgumentsThanTheLimit_whenWorded_thenTheRestAreCounted() {
        val args = (1..12).associate { "k$it" to "v$it" }

        val text = ToolResultsPrompt.renderBareCall(shippedConfig, listOf(ToolCall("t", args)))

        assertEquals("Calling t with " + (1..10).joinToString(", ") { "k$it=v$it" } + ", and 2 more.", text)
    }

    @Test
    fun givenAValueWhoseCutFallsInASurrogatePair_whenWorded_thenThePairIsNotSplit() {
        val emoji = "\uD83D\uDE00"

        val text = ToolResultsPrompt.renderBareCall(shippedConfig, listOf(ToolCall("t", mapOf("v" to emoji.repeat(61)))))

        assertEquals("Calling t with v=" + emoji.repeat(60) + "....", text)
    }
}
