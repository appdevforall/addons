package org.appdevforall.codeonthego.plugins.aicore.tool

import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult
import org.appdevforall.codeonthego.plugins.aicore.prompt.ToolResultsPrompt
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.shippedConfig
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage.Role
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ToolCallRequest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A natively reported call's result goes back as a [ChatMessage.toolResult] carrying its id, so the backend can
 * send the provider a real call and result pair (ADFA-7340). Every native id gets one, as a provider refuses a
 * call left without a result; a call read from the reply's own text still goes back as user text.
 */
class AgentLoopNativeResultsTest {
    private fun envelope(name: String, path: String) = ToolCallExtractor.renderEnvelope(name, mapOf("path" to path))

    private fun request(id: String, name: String, path: String) = ToolCallRequest(id, name, mapOf("path" to path))

    private val answerRequest = ToolCallRequest("toolu_t", "respond", mapOf("message" to "Here it is."))

    private val prompt = ToolResultsPrompt({ shippedConfig }, "respond")

    private fun loop() =
        AgentLoop(
            formatToolResults = prompt,
            terminalTool = "respond",
            repeatedAfterSuccessTurn = { REPEATED },
            bareCallTurn = { calls -> "Calling " + calls.joinToString { "${it.name} ${it.args["path"]}" } + "." },
            notRunResult = { name -> "NOT RUN $name" },
        )

    /** A native reply: the requests rendered as envelopes after any prose the reply carried in its own text. */
    private fun native(vararg requests: ToolCallRequest, ownText: String = "") =
        AgentLoop.ModelReply(
            text = ownText + requests.joinToString("") { ToolCallExtractor.renderEnvelope(it.name, it.args.orEmpty()) },
            historyText = "",
            nativeCalls = requests.toList(),
        )

    private suspend fun run(
        vararg replies: AgentLoop.ModelReply,
        executeTools: suspend (List<ToolCall>) -> List<ToolResult> = { calls ->
            calls.map { ToolResult.success("read ${it.args["path"]}", "contents") }
        },
    ): List<ChatMessage> {
        var turn = 0
        val history = mutableListOf(ChatMessage(Role.USER, "read a.kt"))
        loop().run(history = history, generate = { replies[turn++] }, executeTools = executeTools)
        return history
    }

    @Test
    fun aNativeCallsResultIsAToolResultCarryingItsId() = runTest {
        val history = run(native(request("toolu_1", "read_file", "a.kt")), AgentLoop.ModelReply("All done."))

        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT), history.map { it.role })
        assertEquals("toolu_1", history[2].toolCallId)
        assertEquals("read_file", history[2].toolName)
        assertTrue(history[2].content.startsWith("<tool_response>\n[read_file] read a.kt"))
    }

    @Test
    fun aBatchOfNativeCallsGetsOneResultEachAndTheirBodiesJoinIntoTheTextTurn() = runTest {
        val a = request("toolu_a", "read_file", "a.kt")
        val b = request("toolu_b", "read_file", "b.kt")

        val history = run(native(a, b), AgentLoop.ModelReply("All done."))

        val results = history.filter { it.role == Role.TOOL }
        assertEquals(listOf("toolu_a", "toolu_b"), results.map { it.toolCallId })
        val calls = listOf(ToolCall("read_file", mapOf("path" to "a.kt")), ToolCall("read_file", mapOf("path" to "b.kt")))
        val text = ToolResultsPrompt.render(
            shippedConfig,
            "respond",
            ToolOutputBudget.DEFAULT.chars(),
            calls,
            listOf(ToolResult.success("read a.kt", "contents"), ToolResult.success("read b.kt", "contents")),
        )
        // An old backend that merges TOOL turns into one user turn sends what it was sent before.
        assertEquals(text, results.joinToString("\n\n") { it.content })
    }

    @Test
    fun theSameToolCalledTwiceMatchesEachCallToItsOwnId() = runTest {
        val a = request("toolu_a", "read_file", "a.kt")
        val b = request("toolu_b", "read_file", "b.kt")

        val history = run(native(b, a), AgentLoop.ModelReply("All done."))

        val results = history.filter { it.role == Role.TOOL }
        assertEquals(listOf("toolu_b", "toolu_a"), results.map { it.toolCallId })
        assertTrue(results[0].content.contains("read b.kt"))
        assertTrue(results[1].content.contains("read a.kt"))
    }

    @Test
    fun aTerminalToolBesideRealCallsStillGetsAResultSoEveryIdIsAnswered() = runTest {
        val a = request("toolu_a", "read_file", "a.kt")

        val history = run(native(a, answerRequest), AgentLoop.ModelReply("All done."))

        val results = history.filter { it.role == Role.TOOL }
        assertEquals(listOf("toolu_a", "toolu_t"), results.map { it.toolCallId })
        assertEquals("NOT RUN respond", results[1].content)
    }

    @Test
    fun aNativeCallExtractionDidNotReadStillGetsAResult() = runTest {
        // The reply's text carries only one envelope; the other request reached the loop beside it.
        val a = request("toolu_a", "read_file", "a.kt")
        val lost = request("toolu_x", "read_file", "x.kt")
        val reply = AgentLoop.ModelReply(envelope("read_file", "a.kt"), historyText = "", nativeCalls = listOf(a, lost))

        val history = run(reply, AgentLoop.ModelReply("All done."))

        val results = history.filter { it.role == Role.TOOL }
        assertEquals(listOf("toolu_a", "toolu_x"), results.map { it.toolCallId })
        assertEquals("NOT RUN read_file", results[1].content)
    }

    @Test
    fun aRepeatOfASuccessfulNativeCallGetsTheRepeatPromptAsItsResult() = runTest {
        val history =
            run(
                native(request("toolu_1", "read_file", "a.kt")),
                native(request("toolu_2", "read_file", "a.kt")),
                AgentLoop.ModelReply("All done."),
            )

        assertEquals(
            listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT),
            history.map { it.role },
        )
        assertEquals("toolu_2", history[4].toolCallId)
        assertEquals(REPEATED, history[4].content)
    }

    @Test
    fun aCallFromTheRepliesOwnTextBesideANativeOneGoesBackAsUserTextAfterTheToolResults() = runTest {
        val a = request("toolu_a", "read_file", "a.kt")
        val reply = native(a, ownText = envelope("read_file", "b.kt"))

        val history = run(reply, AgentLoop.ModelReply("All done."))

        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.USER, Role.ASSISTANT), history.map { it.role })
        assertEquals("toolu_a", history[2].toolCallId)
        assertTrue(history[3].content.startsWith("<tool_response>\n[read_file] read b.kt"))
    }

    @Test
    fun aTextModeReplyStillGetsOneUserTurn() = runTest {
        val history = run(AgentLoop.ModelReply(envelope("read_file", "a.kt")), AgentLoop.ModelReply("All done."))

        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT), history.map { it.role })
    }

    @Test
    fun aNativeTerminalCallsAnswerIsKeptAsTheLastAssistantTurn() = runTest {
        // The phone's shape: two paired calls, then respond with no prose. Without the answer, the next prompt
        // follows a tool result and the model does not know what it told the user.
        val history =
            run(
                native(request("toolu_1", "read_sql_template", "notes")),
                native(request("toolu_2", "search_project", "notes")),
                native(answerRequest),
            )

        assertEquals(
            listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT),
            history.map { it.role },
        )
        assertEquals("Here it is.", history.last().content)
    }

    @Test
    fun aNativeTerminalCallsAnswerFollowsTheProseOfItsReplyInOneTurn() = runTest {
        val reply = native(answerRequest, ownText = "Found it.").copy(historyText = "Found it.")

        val history = run(native(request("toolu_1", "read_file", "a.kt")), reply)

        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT), history.map { it.role })
        assertEquals("Found it.\n\nHere it is.", history.last().content)
    }

    @Test
    fun aNativeAnswerSentWithARepeatedCallIsKeptToo() = runTest {
        val history =
            run(
                native(request("toolu_1", "read_file", "a.kt")),
                native(request("toolu_2", "read_file", "a.kt"), answerRequest),
            )

        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT), history.map { it.role })
        assertEquals("Here it is.", history.last().content)
    }

    @Test
    fun aTextModeTerminalCallKeepsItsOwnTextAsItsTurn() = runTest {
        val respond = ToolCallExtractor.renderEnvelope("respond", mapOf("message" to "Here it is."))

        val history = run(AgentLoop.ModelReply(envelope("read_file", "a.kt")), AgentLoop.ModelReply(respond))

        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT), history.map { it.role })
        assertEquals(respond, history.last().content)
    }

    private companion object {
        const val REPEATED = "you repeated it, answer now"
    }
}
