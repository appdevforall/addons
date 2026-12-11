package com.itsaky.androidide.plugins.aicore.prompt

import com.itsaky.androidide.plugins.aicore.models.ToolResult
import com.itsaky.androidide.plugins.aicore.prompt.config.AgentPromptConfig
import com.itsaky.androidide.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.shippedConfig
import com.itsaky.androidide.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.shippedWith
import com.itsaky.androidide.plugins.aicore.tool.ToolCall
import com.itsaky.androidide.plugins.aicore.tool.ToolOutputBudget
import com.itsaky.androidide.plugins.aicore.tool.handlers.ReadTerminalCommandHandler
import com.itsaky.androidide.plugins.aicore.tool.handlers.RunShellCommandHandler
import com.itsaky.androidide.plugins.aicore.tool.handlers.StopTerminalCommandHandler
import com.itsaky.androidide.plugins.services.TerminalCommandResult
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
                "succeeded, but the user cannot see its result: they see only what you write with the " +
                "\"respond\" tool. If the request is now fully done, call \"respond\": for a question, " +
                "its \"message\" is the complete answer itself, written from the result above (never " +
                "only that you read, opened or searched something); for a change you made, say briefly " +
                "what changed. If parts of the request are still undone, do the next one now: call its " +
                "tool, or write that part of the answer yourself. Never reply only to say what you " +
                "will do next, and do not call a tool for a step the user did not ask for.",
            turn,
        )
    }

    @Test
    fun givenAFailedBatch_whenRendering_thenTheFailureIsMarkedAndTheNextToolCueIsOpenEnded() {
        val turn = render(openFile, listOf(ToolResult.failure("File not found", "does not exist")))

        assertTrue(turn.startsWith("<tool_response>\n[open_file] FAILED: File not found\ndoes not exist\n"))
        assertTrue(
            turn.endsWith(
                "A call above FAILED, so what it was for did not happen. Never tell the user it worked. If the " +
                    "error says how to fix the call, fix it and call the tool again now. Otherwise call " +
                    "\"respond\" and say plainly what failed and why.",
            ),
        )
        assertFalse(turn.contains("The action succeeded"))
    }

    @Test
    fun givenTheUsersRequest_whenRendering_thenItIsSaidAgainAfterTheResults() {
        // By the turn after a tool result a small model had lost the question, and answered "the
        // file has been read" to "read it and explain it".
        val turn = ToolResultsPrompt.render(
            shippedConfig, "respond", 4000, openFile, listOf(ToolResult.success("ok")), request = "Read A.kt\nand explain it",
        )

        assertTrue(turn, turn.contains("you still write from your own knowledge. The user asked: \"Read A.kt and explain it\". The action"))
    }

    @Test
    fun givenNoRequest_whenRendering_thenNothingIsSaidAgain() {
        assertFalse(render(openFile, listOf(ToolResult.success("ok"))).contains("The user asked"))
    }

    @Test
    fun givenARequestThatLooksLikeATag_whenRendering_thenItReachesTheModelVerbatim() {
        val turn = ToolResultsPrompt.render(
            shippedConfig, "respond", 4000, openFile, listOf(ToolResult.success("ok")), request = "what is {{TERMINAL_TOOL}}",
        )

        assertTrue(turn, turn.contains("The user asked: \"what is {{TERMINAL_TOOL}}\"."))
    }

    @Test
    fun givenAVeryLongRequest_whenRendering_thenOnlyItsStartIsSaidAgain() {
        val turn = ToolResultsPrompt.render(
            shippedConfig, "respond", 4000, openFile, listOf(ToolResult.success("ok")), request = "x".repeat(5000),
        )

        assertTrue(turn, turn.contains("The user asked: \"" + "x".repeat(ToolResultsPrompt.REQUEST_CHAR_LIMIT) + "…\"."))
    }

    @Test
    fun givenAMixedBatch_whenRendering_thenTheSuccessCueIsNotGiven() {
        // One failure left unaddressed means the task is not done, however many others succeeded.
        val calls = listOf(ToolCall("read_file", emptyMap()), ToolCall("open_file", emptyMap()))

        val turn = render(calls, listOf(ToolResult.success("read"), ToolResult.failure("nope")))

        assertTrue(turn.contains("[read_file] read\n</tool_response>\n\n<tool_response>\n[open_file] FAILED: nope"))
        assertTrue(turn.endsWith("say plainly what failed and why."))
        assertFalse(turn.contains("The action succeeded"))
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

        assertTrue(turn.contains("If the request is now fully done, call \"answer\":"))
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

        assertEquals(render(openFile, listOf(ToolResult.success("ok"))), turn)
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
}
