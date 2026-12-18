package org.appdevforall.codeonthego.plugins.aicore.tool

import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult
import org.appdevforall.codeonthego.plugins.aicore.prompt.ToolResultsPrompt
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.shippedConfig
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage.Role
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A natively calling backend's reply that calls tools and writes nothing (ADFA-7340). The provider is sent no
 * `tool_use` block, so without a turn of its own the model never sees that it made the call: the results reach
 * it as user text after its own request, and it asks for the same call again.
 */
class AgentLoopBareCallTest {
    private fun call(name: String, path: String) = """<tool_call>{"tool":"$name","args":{"path":"$path"}}</tool_call>"""

    private val answer = """<tool_call>{"tool":"respond","args":{"message":"Here it is."}}</tool_call>"""

    private fun loop() =
        AgentLoop(
            formatToolResults = ToolResultsPrompt({ shippedConfig }, "respond"),
            terminalTool = "respond",
            repeatedAfterSuccessTurn = { REPEATED },
            bareCallTurn = { calls -> "Calling " + calls.joinToString { "${it.name} ${it.args["path"]}" } + "." },
        )

    private suspend fun run(vararg replies: AgentLoop.ModelReply): List<ChatMessage> =
        runWith(*replies) { calls -> calls.map { ToolResult.success("read", "contents") } }.first

    private suspend fun runWith(
        vararg replies: AgentLoop.ModelReply,
        executeTools: suspend (List<ToolCall>) -> List<ToolResult>,
    ): Pair<List<ChatMessage>, AgentLoop.Result> {
        var turn = 0
        val history = mutableListOf(ChatMessage(Role.USER, "read a.kt"))
        val result = loop().run(history = history, generate = { replies[turn++] }, executeTools = executeTools)
        return history to result
    }

    private fun bare(text: String) = AgentLoop.ModelReply(text, historyText = "")

    private fun native(prose: String, text: String) = AgentLoop.ModelReply("$prose $text", historyText = prose)

    private fun roles(history: List<ChatMessage>) = history.map { it.role }

    private val failing: suspend (List<ToolCall>) -> List<ToolResult> =
        { calls -> calls.map { ToolResult.failure("no", "detail") } }

    @Test
    fun aBareNativeCallIsStoredAsTheModelsTurnBeforeItsResults() = runTest {
        val history = run(AgentLoop.ModelReply(call("read_file", "a.kt"), historyText = ""), AgentLoop.ModelReply("All done."))

        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT), history.map { it.role })
        assertEquals("Calling read_file a.kt.", history[1].content)
        assertTrue(history[2].content.startsWith("<tool_response>"))
    }

    @Test
    fun aNativeCallWithProseStoresTheProseThenTheCall() = runTest {
        val history = run(native("Reading it.", call("read_file", "a.kt")), AgentLoop.ModelReply("All done."))

        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT), roles(history))
        assertEquals("Reading it.\n\nCalling read_file a.kt.", history[1].content)
    }

    @Test
    fun aNativeReplyWithProseAndSeveralCallsStoresTheProseThenEveryCall() = runTest {
        val history =
            run(
                native("Reading both.", call("read_file", "a.kt") + call("read_file", "b.kt")),
                AgentLoop.ModelReply("All done."),
            )

        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT), roles(history))
        assertEquals("Reading both.\n\nCalling read_file a.kt, read_file b.kt.", history[1].content)
    }

    @Test
    fun aTextModeReplyKeepsItsOwnTextBecauseItAlreadyHoldsTheCall() = runTest {
        val written = "Reading it. ${call("read_file", "a.kt")}"

        val history = run(AgentLoop.ModelReply(written), AgentLoop.ModelReply("All done."))

        assertEquals(written, history[1].content)
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT), roles(history))
    }

    @Test
    fun aBareBatchOfSeveralCallsIsStoredAsOneTurnNamingEach() = runTest {
        val history = run(bare(call("read_file", "a.kt") + call("read_file", "b.kt")), AgentLoop.ModelReply("All done."))

        assertEquals("Calling read_file a.kt, read_file b.kt.", history[1].content)
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT), roles(history))
    }

    @Test
    fun aTerminalToolBesideRealCallsIsLeftOutOfTheStoredCall() = runTest {
        val history = run(bare(call("read_file", "a.kt") + answer), AgentLoop.ModelReply("All done."))

        assertEquals("Calling read_file a.kt.", history[1].content)
        assertTrue(history[2].content.startsWith("<tool_response>"))
    }

    @Test
    fun aCallRunEndedAsRepeatedLeavesNoCallTurnWithoutResults() = runTest {
        val (history, result) =
            runWith(
                bare(call("read_file", "a.kt")),
                bare(call("read_file", "a.kt")),
                bare(call("read_file", "a.kt")),
                executeTools = failing,
            )

        assertEquals(AgentLoop.StopReason.REPEATED, result.reason)
        // Two batches ran: each a call turn then its results; the third was refused and has no turn.
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT, Role.USER), roles(history))
        assertEquals(Role.USER, history.last().role)
    }

    @Test
    fun aCallRunEndedAsCyclingLeavesNoCallTurnWithoutResults() = runTest {
        val a = bare(call("read_file", "a.kt"))
        val b = bare(call("read_file", "b.kt"))

        val (history, result) = runWith(a, b, a, b, a) { calls -> calls.map { ToolResult.success("read", "contents") } }

        assertEquals(AgentLoop.StopReason.CYCLING, result.reason)
        assertEquals(Role.USER, history.last().role)
        assertEquals(4, history.count { it.role == Role.ASSISTANT })
    }

    @Test
    fun aRepeatThatAlsoAnswersLeavesNoCallTurnWithoutResults() = runTest {
        val (history, result) =
            runWith(bare(call("read_file", "a.kt")), bare(call("read_file", "a.kt") + answer)) { calls ->
                calls.map { ToolResult.success("read", "contents") }
            }

        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER), roles(history))
    }

    @Test
    fun aSecondRepeatAfterTheAnswerWasAskedForLeavesNoCallTurnWithoutResults() = runTest {
        val (history, result) =
            runWith(
                bare(call("read_file", "a.kt")),
                bare(call("read_file", "a.kt")),
                bare(call("read_file", "a.kt")),
            ) { calls -> calls.map { ToolResult.success("read", "contents") } }

        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        // The first repeat's call turn is shown before the prompt asking for the answer; the second has none.
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT, Role.USER), roles(history))
        assertEquals(REPEATED, history.last().content)
    }

    @Test
    fun aRepeatWithProseIsShownAsProseThenCallBeforeTheTurnThatAsksForTheAnswer() = runTest {
        val history =
            run(
                bare(call("read_file", "a.kt")),
                native("Again.", call("read_file", "a.kt")),
                bare(answer),
            )

        assertEquals("Again.\n\nCalling read_file a.kt.", history[3].content)
        assertEquals(REPEATED, history[4].content)
    }

    @Test
    fun aBareAnswerAddsNoTurn() = runTest {
        // The terminal tool alone ends the run with the answer; there is no later turn to show it to.
        val history = run(AgentLoop.ModelReply(answer, historyText = ""))

        assertEquals(listOf(Role.USER), history.map { it.role })
    }

    @Test
    fun aBareRepeatOfASuccessfulCallIsShownBeforeTheTurnThatAsksForTheAnswer() = runTest {
        val history =
            run(
                AgentLoop.ModelReply(call("read_file", "a.kt"), historyText = ""),
                AgentLoop.ModelReply(call("read_file", "a.kt"), historyText = ""),
                AgentLoop.ModelReply(answer, historyText = ""),
            )

        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT, Role.USER), history.map { it.role })
        assertEquals("Calling read_file a.kt.", history[3].content)
        assertEquals(REPEATED, history[4].content)
    }

    private companion object {
        const val REPEATED = "you repeated it, answer now"
    }
}
