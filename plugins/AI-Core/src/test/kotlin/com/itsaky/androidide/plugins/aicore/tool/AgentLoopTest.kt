package com.itsaky.androidide.plugins.aicore.tool

import com.itsaky.androidide.plugins.aicore.models.ToolResult
import com.itsaky.androidide.plugins.aicore.prompt.ToolResultsPrompt
import com.itsaky.androidide.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.shippedConfig
import com.itsaky.androidide.plugins.services.LlmInferenceService.ChatMessage
import com.itsaky.androidide.plugins.services.LlmInferenceService.ChatMessage.Role
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [AgentLoop] — the agentic tool-loop, tested in isolation from
 * Android/streaming via plain fakes for generation and tool execution.
 */
class AgentLoopTest {

    /** Records the turns it was given and returns scripted model responses in order. */
    private class ScriptedModel(private val responses: List<String>) {
        val turns = mutableListOf<List<ChatMessage>>()
        var calls = 0
        suspend fun generate(history: List<ChatMessage>): AgentLoop.ModelReply {
            turns += history
            val r = responses.getOrElse(calls) { responses.last() }
            calls++
            return AgentLoop.ModelReply(r)
        }
    }

    /** A loop worded by the shipped `agent_loop.yml`, as the ViewModel builds it. */
    private fun agentLoop(
        maxIterations: Int = AgentLoop.DEFAULT_MAX_ITERATIONS,
        maxConsecutiveRepeats: Int = AgentLoop.DEFAULT_MAX_CONSECUTIVE_REPEATS,
        terminalTool: String? = null,
        toolOutputCharLimit: Int = ToolOutputBudget.DEFAULT_CHARS,
        unfinishedTurn: (suspend () -> String)? = null,
    ) = AgentLoop(
        formatToolResults = ToolResultsPrompt({ shippedConfig }, "respond") { toolOutputCharLimit },
        maxIterations = maxIterations,
        maxConsecutiveRepeats = maxConsecutiveRepeats,
        terminalTool = terminalTool,
        unfinishedTurn = unfinishedTurn,
    )

    /** The loop the ViewModel runs: ends on "respond", and asks an unfinished run to finish. */
    private fun finishingLoop() = agentLoop(
        terminalTool = "respond",
        unfinishedTurn = { UNFINISHED },
    )

    /** [finishingLoop], also asking a run that owes a tool for it. */
    private fun verifyingLoop() = AgentLoop(
        formatToolResults = ToolResultsPrompt({ shippedConfig }, "respond"),
        terminalTool = "respond",
        unfinishedTurn = { UNFINISHED },
        requiredToolTurn = { tool -> "$REQUIRED $tool" },
    )

    /** Every tool name the run executed, in order. */
    private class ToolRecorder {
        val names = mutableListOf<String>()
        suspend fun execute(calls: List<ToolCall>): List<ToolResult> {
            names += calls.map { it.name }
            return calls.map { ToolResult.success("ok", "result") }
        }
    }

    private val respond = """<tool_call>{"tool":"respond","args":{"message":"Done."}}</tool_call>"""

    private fun toolCall(name: String) = """<tool_call>{"tool":"$name","args":{}}</tool_call>"""

    /** A call whose argument sets its signature apart from the same tool called on another path. */
    private fun toolCall(name: String, path: String) =
        """<tool_call>{"tool":"$name","args":{"path":"$path"}}</tool_call>"""

    @Test
    fun givenAModelThatCallsNoTools_whenTheLoopRuns_thenItStopsAfterOneTurn() = runTest {
        val model = ScriptedModel(listOf("All done — here is your answer."))
        val history = mutableListOf(ChatMessage(Role.USER, "hello"))
        var toolsInvoked = 0

        val result = agentLoop().run(
            history = history,
            generate = model::generate,
            executeTools = { toolsInvoked++; emptyList() }
        )

        assertTrue(result.completed)
        assertEquals(1, result.turns)
        assertEquals(1, model.calls)
        assertEquals(0, toolsInvoked)
        // history now: user + one assistant turn
        assertEquals(2, history.size)
        assertEquals(Role.ASSISTANT, history[1].role)
    }

    @Test
    fun givenACallToRunInstead_whenTheLoopRuns_thenThatCallRunsAndIsTheOneKeptInTheHistory() = runTest {
        // A model shown the blind edit it sent sends it again; shown a read, it goes on from the file.
        val edit = """<tool_call>{"tool":"edit_file","args":{"file_path":"A.kt","old_string":"guess","new_string":"x"}}</tool_call>"""
        val model = ScriptedModel(listOf(edit, """<tool_call>{"tool":"respond","args":{"message":"Done."}}</tool_call>"""))
        val history = mutableListOf(ChatMessage(Role.USER, "change it"))
        val ran = mutableListOf<ToolCall>()
        val read = ToolCall("read_file", mapOf("file_path" to "A.kt"))

        agentLoop(terminalTool = "respond").run(
            history = history,
            generate = model::generate,
            executeTools = { calls -> ran += calls; calls.map { ToolResult.success("ok", "the text") } },
            lookFirst = { call -> read.takeIf { call.name == "edit_file" } },
        )

        assertEquals(listOf(read), ran)
        assertEquals("""<tool_call>{"tool":"read_file","args":{"file_path":"A.kt"}}</tool_call>""", history[1].content)
        assertTrue(history[2].content, history[2].content.startsWith("<tool_response>\n[read_file] ok"))
        assertFalse(history.any { it.content.contains("guess") })
    }

    @Test
    fun givenAReadRunInPlaceOfAChange_whenTheModelThenAnswersWithoutMakingIt_thenTheChangeCountsAsNotMade() = runTest {
        // Shown the file, the model answered "added"; nothing had been.
        val edit = """<tool_call>{"tool":"edit_file","args":{"path":"A.kt","old_string":"guess","new_string":"x"}}</tool_call>"""
        val done = """<tool_call>{"tool":"respond","args":{"message":"Added."}}</tool_call>"""
        val model = ScriptedModel(listOf(edit, done, done))
        val history = mutableListOf(ChatMessage(Role.USER, "change it"))
        var toldNotMade = false

        val result = AgentLoop(
            formatToolResults = ToolResultsPrompt({ shippedConfig }, "respond"),
            terminalTool = "respond",
            unappliedWriteTurn = { UNAPPLIED },
            lookedFirstTurn = { "STILL TO MAKE" },
        ).run(
            history = history,
            generate = model::generate,
            executeTools = { calls -> calls.map { ToolResult.success("ok", "the text") } },
            pathsOf = { call -> setOfNotNull(call.args["path"]?.toString()) },
            writesFiles = { it.name == "edit_file" },
            events = object : AgentLoop.Events {
                override suspend fun onChangeNotMade(turn: Int) { toldNotMade = true }
            },
            lookFirst = { call -> ToolCall("read_file", mapOf("path" to "A.kt")).takeIf { call.name == "edit_file" } },
        )

        assertTrue(history[2].content, history[2].content.endsWith(" STILL TO MAKE"))
        assertEquals(UNAPPLIED, history[4].content)
        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertTrue(toldNotMade)
    }

    @Test
    fun givenTheUsersRequest_whenAToolBatchFinishes_thenTheResultsTurnSaysItAgain() = runTest {
        // Without it the model answered "the file has been read" to "read it and explain it".
        val model = ScriptedModel(
            listOf(
                """<tool_call>{"tool":"read_file","args":{"file_path":"A.kt"}}</tool_call>""",
                """<tool_call>{"tool":"respond","args":{"message":"It prints a greeting."}}</tool_call>""",
            )
        )
        val history = mutableListOf(ChatMessage(Role.USER, "Read A.kt and explain it"))

        agentLoop(terminalTool = "respond").run(
            history = history,
            generate = model::generate,
            executeTools = { calls -> calls.map { ToolResult.success("ok", "fun main() = println(\"hi\")") } },
            request = "Read A.kt and explain it",
        )

        assertTrue(history[2].content, history[2].content.contains("The user asked: \"Read A.kt and explain it\"."))
    }

    @Test
    fun givenNothingToRunInstead_whenTheLoopRuns_thenTheCallRunsAsSent() = runTest {
        val edit = """<tool_call>{"tool":"edit_file","args":{"file_path":"A.kt","old_string":"a","new_string":"b"}}</tool_call>"""
        val model = ScriptedModel(listOf(edit, """<tool_call>{"tool":"respond","args":{"message":"Done."}}</tool_call>"""))
        val history = mutableListOf(ChatMessage(Role.USER, "change it"))
        val ran = mutableListOf<String>()

        agentLoop(terminalTool = "respond").run(
            history = history,
            generate = model::generate,
            executeTools = { calls -> ran += calls.map { it.name }; calls.map { ToolResult.success("ok") } },
            lookFirst = { null },
        )

        assertEquals(listOf("edit_file"), ran)
        assertEquals(edit, history[1].content)
    }

    @Test
    fun givenAModelThatCallsTheTerminalTool_whenTheLoopRuns_thenItFinishesViaOnFinalAnswerWithoutDispatchingIt() = runTest {
        // Terminal tool ("respond") finishes via onFinalAnswer and is never dispatched.
        val model = ScriptedModel(
            listOf("""<tool_call>{"tool":"respond","args":{"message":"All set!"}}</tool_call>""")
        )
        val history = mutableListOf(ChatMessage(Role.USER, "hi"))
        var toolsInvoked = 0
        var finalTurn = -1
        var finalMessage: String? = null

        val result = agentLoop(terminalTool = "respond").run(
            history = history,
            generate = model::generate,
            executeTools = { toolsInvoked++; emptyList() },
            events = object : AgentLoop.Events {
                override suspend fun onFinalAnswer(turn: Int, message: String) {
                    finalTurn = turn
                    finalMessage = message
                }
            }
        )

        assertTrue(result.completed)
        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        assertEquals(1, result.turns)
        assertEquals(0, toolsInvoked)          // terminal tool is NOT dispatched
        assertEquals(1, finalTurn)
        assertEquals("All set!", finalMessage)
    }

    @Test
    fun givenATerminalCallUnderAnAlternateKey_whenTheLoopRuns_thenTheAnswerStillReachesOnFinalAnswer() = runTest {
        // Models substitute "text" for "message", which dropped the finished answer entirely.
        val model = ScriptedModel(
            listOf("""<tool_call>{"tool":"respond","args":{"text":"All set!"}}</tool_call>""")
        )
        val history = mutableListOf(ChatMessage(Role.USER, "hi"))
        var finalMessage: String? = null

        val result = agentLoop(terminalTool = "respond").run(
            history = history,
            generate = model::generate,
            executeTools = { emptyList() },
            events = object : AgentLoop.Events {
                override suspend fun onFinalAnswer(turn: Int, message: String) { finalMessage = message }
            }
        )

        assertTrue(result.completed)
        assertEquals("All set!", finalMessage)
    }

    @Test
    fun givenTheTerminalToolNamedInAnotherCase_whenTheLoopRuns_thenItStillEndsTheRun() = runTest {
        // A cloud backend ignores the GBNF, so `Respond` and `  respond ` both arrive. Matched by
        // equality they are ordinary tool calls, and an ordinary call gets routed — which is how a
        // contributed tool ends up being handed the user's final answer instead of the user.
        val model = ScriptedModel(
            listOf("""<tool_call>{"tool":"Respond","args":{"message":"All set!"}}</tool_call>""")
        )
        val history = mutableListOf(ChatMessage(Role.USER, "hi"))
        var toolsInvoked = 0
        var finalMessage: String? = null

        val result = agentLoop(terminalTool = "respond").run(
            history = history,
            generate = model::generate,
            executeTools = { toolsInvoked++; emptyList() },
            events = object : AgentLoop.Events {
                override suspend fun onFinalAnswer(turn: Int, message: String) { finalMessage = message }
            }
        )

        assertTrue(result.completed)
        assertEquals(0, toolsInvoked)
        assertEquals("All set!", finalMessage)
    }

    @Test
    fun givenAReplyWhoseHistoryTextDiffers_whenTheLoopRuns_thenTheTranscriptKeepsTheHistoryText() = runTest {
        // A natively-calling backend hands over the envelopes for extraction only: shown its own
        // calls as text, the model starts writing the next one in a format that does not run.
        val call = toolCall("read_file")
        val replies = listOf(
            AgentLoop.ModelReply(text = "Reading it. $call", historyText = "Reading it."),
            AgentLoop.ModelReply(text = "All done."),
        )
        var turn = 0
        val history = mutableListOf(ChatMessage(Role.USER, "read MainActivity.kt"))
        val executed = mutableListOf<List<ToolCall>>()

        val result = agentLoop().run(
            history = history,
            generate = { replies[turn++] },
            executeTools = { calls ->
                executed += calls
                listOf(ToolResult.success("contents", "MainActivity.kt"))
            }
        )

        assertTrue(result.completed)
        // The call still ran, so extraction read the envelope...
        assertEquals(1, executed.size)
        assertEquals("read_file", executed[0][0].name)
        // ...but the stored turn carries neither it nor its envelope.
        assertEquals("Reading it.", history[1].content)
        assertFalse(history[1].content.contains("<tool_call>"))
    }

    @Test
    fun givenACallWithNoProseBesideIt_whenTheLoopRuns_thenNoEmptyTurnIsStored() = runTest {
        // Gemini rejects a content part with empty text, so the turn is left out rather than
        // stored blank; the tool results that follow name the call.
        val replies = listOf(
            AgentLoop.ModelReply(text = toolCall("read_file"), historyText = ""),
            AgentLoop.ModelReply(text = "All done."),
        )
        var turn = 0
        val history = mutableListOf(ChatMessage(Role.USER, "read MainActivity.kt"))

        agentLoop().run(
            history = history,
            generate = { replies[turn++] },
            executeTools = { listOf(ToolResult.success("contents", "MainActivity.kt")) }
        )

        // user, user(tool results), assistant("All done.") — no blank turn between the first two.
        assertEquals(3, history.size)
        assertEquals(Role.USER, history[1].role)
        assertTrue(history[1].content.startsWith("<tool_response>"))
    }

    @Test
    fun givenAModelThatCallsAToolThenAnswers_whenTheLoopRuns_thenItChainsTheToolAndFinishes() = runTest {
        // Turn 1: model calls a tool. Turn 2: sees results, gives final answer.
        val model = ScriptedModel(
            listOf(
                "Let me look. ${toolCall("open_file")}",
                "Opened it. Done."
            )
        )
        val history = mutableListOf(ChatMessage(Role.USER, "open MainActivity.java"))
        val executed = mutableListOf<List<ToolCall>>()

        val result = agentLoop().run(
            history = history,
            generate = model::generate,
            executeTools = { calls ->
                executed += calls
                listOf(ToolResult.success("Opened file in editor", "path/to/MainActivity.java"))
            }
        )

        assertTrue(result.completed)
        assertEquals(2, result.turns)
        assertEquals(2, model.calls)
        assertEquals(1, executed.size)
        assertEquals("open_file", executed[0][0].name)

        // Turn 2 must get the fed-back results as their own USER turn, not folded into turn 1.
        val secondTurnInput = model.turns[1]
        assertEquals(3, secondTurnInput.size)
        assertEquals(Role.ASSISTANT, secondTurnInput[1].role)
        assertEquals(Role.USER, secondTurnInput[2].role)
        assertTrue(
            "2nd turn should include tool results",
            secondTurnInput[2].content.contains("<tool_response>") &&
                secondTurnInput[2].content.contains("MainActivity.java")
        )

        // history: user, assistant(turn1), user(tool results), assistant(turn2)
        assertEquals(4, history.size)
        assertEquals(Role.USER, history[2].role)
        assertTrue(history[2].content.startsWith("<tool_response>"))
    }

    @Test
    fun givenARunThatReachesTheStepLimit_whenEachTurnStarts_thenItIsAnnouncedWithItsNumberAndTheLimit() = runTest {
        // The status line counts steps the way the limit does, so the user sees the limit coming.
        val model = ScriptedModel(
            listOf(
                "step1 ${toolCall("list_files")}",
                "step2 ${toolCall("read_file")}",
                "step3 ${toolCall("search_project")}"
            )
        )
        val announced = mutableListOf<Pair<Int, Int>>()
        val announcedBeforeEachReply = mutableListOf<Int>()

        agentLoop(maxIterations = 3).run(
            history = mutableListOf(ChatMessage(Role.USER, "keep going")),
            generate = { turns ->
                announcedBeforeEachReply += announced.size
                model.generate(turns)
            },
            executeTools = { listOf(ToolResult.success("ok")) },
            events = object : AgentLoop.Events {
                override suspend fun onTurnStarted(turn: Int, maxTurns: Int) {
                    announced += turn to maxTurns
                }
            }
        )

        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), announced)
        assertEquals(listOf(1, 2, 3), announcedBeforeEachReply)
    }

    @Test
    fun givenAModelThatKeepsCallingDistinctTools_whenTheLoopRuns_thenItStopsAtTheIterationCap() = runTest {
        // Distinct calls each turn so stuck-detection doesn't fire before the cap.
        val model = ScriptedModel(
            listOf(
                "step1 ${toolCall("list_files")}",
                "step2 ${toolCall("read_file")}",
                "step3 ${toolCall("search_project")}"
            )
        )
        val history = mutableListOf(ChatMessage(Role.USER, "keep going"))
        var maxReachedTurns = -1
        var toolBatches = 0

        val result = agentLoop(maxIterations = 3).run(
            history = history,
            generate = model::generate,
            executeTools = { toolBatches++; listOf(ToolResult.success("ok")) },
            events = object : AgentLoop.Events {
                override suspend fun onMaxIterationsReached(turns: Int) { maxReachedTurns = turns }
            }
        )

        assertFalse(result.completed)
        assertEquals(AgentLoop.StopReason.MAX_ITERATIONS, result.reason)
        assertEquals(3, result.turns)
        assertEquals(3, model.calls)
        assertEquals(3, toolBatches)
        assertEquals(3, maxReachedTurns)
    }

    @Test
    fun givenAModelThatRepeatsAToolCallThatSucceeded_whenTheLoopRuns_thenItEndsWithoutRunningItAgain() = runTest {
        val model = ScriptedModel(listOf(toolCall("list_files")))  // same call every turn
        val history = mutableListOf(ChatMessage(Role.USER, "go"))
        var repeatedTurns = -1
        var toolBatches = 0

        val result = agentLoop(maxIterations = 8).run(
            history = history,
            generate = model::generate,
            executeTools = { toolBatches++; listOf(ToolResult.success("ok")) },
            events = object : AgentLoop.Events {
                override suspend fun onRepeatedToolCalls(turns: Int) { repeatedTurns = turns }
            }
        )

        // The work already succeeded, so a re-request means "done" — not an error.
        assertTrue(result.completed)
        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        assertEquals(2, result.turns)
        assertEquals(1, toolBatches)     // the side effect runs exactly once
        assertEquals(-1, repeatedTurns)  // no "kept requesting the same action" warning
    }

    @Test
    fun givenAModelThatRepeatsAToolCallThatFailed_whenTheLoopRuns_thenItStopsAfterToleratingBoundedRepeats() = runTest {
        val model = ScriptedModel(listOf(toolCall("list_files")))  // same call every turn
        val history = mutableListOf(ChatMessage(Role.USER, "go"))
        var repeatedTurns = -1
        var toolBatches = 0

        // A failed batch keeps the retry tolerance: one repeat allowed, the second aborts.
        val result = agentLoop(maxIterations = 8).run(
            history = history,
            generate = model::generate,
            executeTools = { toolBatches++; listOf(ToolResult.failure("nope")) },
            events = object : AgentLoop.Events {
                override suspend fun onRepeatedToolCalls(turns: Int) { repeatedTurns = turns }
            }
        )

        assertFalse(result.completed)
        assertEquals(AgentLoop.StopReason.REPEATED, result.reason)
        assertEquals(3, result.turns)   // turn1 + one tolerated repeat, abort on turn3
        assertEquals(3, repeatedTurns)
        assertEquals(2, toolBatches)    // executed twice, then stopped
    }

    @Test
    fun givenMaxConsecutiveRepeatsOfOne_whenAFailedCallIsRepeated_thenItStopsOnTheSecondTurn() = runTest {
        val model = ScriptedModel(listOf(toolCall("list_files")))
        val history = mutableListOf(ChatMessage(Role.USER, "go"))
        var toolBatches = 0

        val result = agentLoop(maxIterations = 8, maxConsecutiveRepeats = 1).run(
            history = history,
            generate = model::generate,
            executeTools = { toolBatches++; listOf(ToolResult.failure("nope")) }
        )

        assertEquals(AgentLoop.StopReason.REPEATED, result.reason)
        assertEquals(2, result.turns)
        assertEquals(1, toolBatches)
    }

    @Test
    fun givenATurnCoEmittingRespondAndARealTool_whenTheLoopRuns_thenTheRealToolStillRuns() = runTest {
        // `respond` co-emitted with a real tool must not drop the real tool.
        val model = ScriptedModel(
            listOf(
                """<tool_call>{"tool":"open_file","args":{"file_path":"MainActivity.java"}}</tool_call>""" +
                    """<tool_call>{"tool":"respond","args":{"message":"Opening it."}}</tool_call>""",
                "Done."
            )
        )
        val history = mutableListOf(ChatMessage(Role.USER, "open MainActivity"))
        val executed = mutableListOf<List<ToolCall>>()

        val result = agentLoop(terminalTool = "respond").run(
            history = history,
            generate = model::generate,
            executeTools = { calls ->
                executed += calls
                listOf(ToolResult.success("Opened file in editor", "path/MainActivity.java"))
            }
        )

        assertTrue(result.completed)
        assertEquals(1, executed.size)
        assertEquals(listOf("open_file"), executed[0].map { it.name })  // respond dropped, open_file kept
    }

    @Test
    fun givenATurnWithOnlyTheTerminalTool_whenTheLoopRuns_thenItFinishesImmediately() = runTest {
        val model = ScriptedModel(
            listOf("""<tool_call>{"tool":"respond","args":{"message":"Hi!"}}</tool_call>""")
        )
        val history = mutableListOf(ChatMessage(Role.USER, "hello"))
        var toolsInvoked = 0
        var finalMessage: String? = null

        val result = agentLoop(terminalTool = "respond").run(
            history = history,
            generate = model::generate,
            executeTools = { toolsInvoked++; emptyList() },
            events = object : AgentLoop.Events {
                override suspend fun onFinalAnswer(turn: Int, message: String) { finalMessage = message }
            }
        )

        assertTrue(result.completed)
        assertEquals(1, result.turns)
        assertEquals(0, toolsInvoked)
        assertEquals("Hi!", finalMessage)
    }

    @Test
    fun givenAToolThenAnswerRun_whenTheLoopRuns_thenEventsFireForEachModelTurnAndToolBatch() = runTest {
        val model = ScriptedModel(listOf(toolCall("read_file"), "done"))
        val history = mutableListOf(ChatMessage(Role.USER, "read it"))
        val modelTurns = mutableListOf<Int>()
        val toolTurns = mutableListOf<Int>()

        agentLoop().run(
            history = history,
            generate = model::generate,
            executeTools = { listOf(ToolResult.success("contents")) },
            events = object : AgentLoop.Events {
                override suspend fun onModelTurn(turn: Int, text: String) { modelTurns += turn }
                override suspend fun onToolResults(turn: Int, calls: List<ToolCall>, results: List<ToolResult>) { toolTurns += turn }
            }
        )

        assertEquals(listOf(1, 2), modelTurns)
        assertEquals(listOf(1), toolTurns)
    }

    @Test
    fun givenAFailingTool_whenTheLoopRuns_thenTheResultsAreFedBackAsFAILED() = runTest {
        val model = ScriptedModel(listOf(toolCall("open_file"), "acknowledged"))
        val history = mutableListOf(ChatMessage(Role.USER, "open nope"))

        agentLoop().run(
            history = history,
            generate = model::generate,
            executeTools = { listOf(ToolResult.failure("File not found", "does not exist")) }
        )

        val fedBack = history.first { it.role == Role.USER && it.content.startsWith("<tool_response>") }
        assertTrue(fedBack.content.contains("FAILED"))
        assertTrue(fedBack.content.contains("File not found"))
    }

    @Test
    fun givenLongToolOutput_whenTheLoopRuns_thenItIsTruncatedBeforeFeedingBack() = runTest {
        val big = "x".repeat(10_000)
        val model = ScriptedModel(listOf(toolCall("read_file"), "ok"))
        val history = mutableListOf(ChatMessage(Role.USER, "read big"))

        agentLoop(toolOutputCharLimit = 500).run(
            history = history,
            generate = model::generate,
            executeTools = { listOf(ToolResult.success("read", big)) }
        )

        val fedBack = history.first { it.content.startsWith("<tool_response>") }
        assertTrue(fedBack.content.contains("truncated"))
        assertFalse("full 10k output must not be fed back", fedBack.content.contains(big))
    }

    @Test
    fun givenATranscript_whenRenderTranscriptIsCalled_thenItLabelsAssistantTurnsAndAddsNoTrailingCue() {
        val loop = agentLoop()
        val transcript = loop.renderTranscript(
            listOf(
                ChatMessage(Role.USER, "hi"),
                ChatMessage(Role.ASSISTANT, "hello"),
                ChatMessage(Role.USER, "Tool results:\n[list_files] ok")
            )
        )
        assertTrue(transcript.contains("hi"))
        assertTrue(transcript.contains("Assistant: hello"))
        assertTrue(transcript.contains("Tool results:"))
        // Must not append a trailing "Assistant:" cue (the backend adds its own).
        assertFalse("must not append a trailing Assistant cue", transcript.trimEnd().endsWith("Assistant:"))
    }

    @Test
    fun givenAReplyWhoseToolCallCouldNotBeParsed_whenTheLoopRuns_thenItStopsUnparsableRatherThanCompleted() = runTest {
        // ADFA-5410: this returned COMPLETED, so a run that did nothing looked like a finished one.
        val model = ScriptedModel(
            listOf("""<tool_call>{"tool":"edit_file","args":{"new_string":"<View a="b"/>"}}</tool_call>""")
        )
        val history = mutableListOf(ChatMessage(Role.USER, "add a view"))
        var reported: ToolCallExtractor.UnparsedReply? = null

        val result = agentLoop().run(
            history = history,
            generate = model::generate,
            executeTools = { emptyList() },
            events = object : AgentLoop.Events {
                override suspend fun onUnparsedReply(turn: Int, reason: ToolCallExtractor.UnparsedReply) {
                    reported = reason
                }
            }
        )

        assertFalse(result.completed)
        assertEquals(AgentLoop.StopReason.UNPARSABLE, result.reason)
        assertEquals(ToolCallExtractor.UnparsedReply.MALFORMED, reported)
    }

    @Test
    fun givenAnOrdinaryProseReply_whenTheLoopRuns_thenItStillCompletesWithoutReportingAFailure() = runTest {
        val model = ScriptedModel(listOf("Hi! What shall we build?"))
        var reported = false

        val result = agentLoop().run(
            history = mutableListOf(ChatMessage(Role.USER, "hi")),
            generate = model::generate,
            executeTools = { emptyList() },
            events = object : AgentLoop.Events {
                override suspend fun onUnparsedReply(turn: Int, reason: ToolCallExtractor.UnparsedReply) {
                    reported = true
                }
            }
        )

        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        assertFalse(reported)
    }

    @Test
    fun givenTheModelGivesUpAfterAFailedTool_whenTheLoopRuns_thenTheRunIsNotReportedComplete() =
        runTest {
            val model = ScriptedModel(listOf(toolCall("open_file"), "I could not open that file."))
            var abandonedTurn = 0

            val result = agentLoop().run(
                history = mutableListOf(ChatMessage(Role.USER, "open nope")),
                generate = model::generate,
                executeTools = { listOf(ToolResult.failure("File not found", "does not exist")) },
                events = object : AgentLoop.Events {
                    override suspend fun onAbandonedAfterFailure(turn: Int) {
                        abandonedTurn = turn
                    }
                }
            )

            assertFalse("the request was never met", result.completed)
            assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
            assertEquals(2, abandonedTurn)
        }

    @Test
    fun givenTheModelStopsAfterASucceedingTool_whenTheLoopRuns_thenTheRunIsComplete() = runTest {
        // The other side of the rule above: nothing is outstanding, so this really is done.
        val model = ScriptedModel(listOf(toolCall("open_file"), "Opened it."))
        var abandoned = false

        val result = agentLoop().run(
            history = mutableListOf(ChatMessage(Role.USER, "open A.kt")),
            generate = model::generate,
            executeTools = { listOf(ToolResult.success("Opened", "A.kt")) },
            events = object : AgentLoop.Events {
                override suspend fun onAbandonedAfterFailure(turn: Int) {
                    abandoned = true
                }
            }
        )

        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        assertTrue(result.completed)
        assertFalse(abandoned)
    }

    @Test
    fun givenAModelRotatingBetweenSeenActions_whenTheLoopRuns_thenItStopsAsCyclingBeforeTheStepCap() = runTest {
        // Three reads in a cycle: never two identical turns in a row, so the repeat guard — which
        // only compares a turn against the one before it — never sees anything wrong.
        val model = ScriptedModel(
            listOf(
                toolCall("open_file"),
                toolCall("read_build_output"),
                toolCall("search_project"),
                toolCall("open_file"),
                toolCall("read_build_output"),
                toolCall("search_project"),
            )
        )
        val history = mutableListOf(ChatMessage(Role.USER, "fix the build"))
        var cycledTurns = -1
        var maxReachedTurns = -1
        var toolBatches = 0

        val result = agentLoop(maxIterations = 16).run(
            history = history,
            generate = model::generate,
            executeTools = { toolBatches++; listOf(ToolResult.success("ok")) },
            events = object : AgentLoop.Events {
                override suspend fun onNoProgressCycle(turns: Int, staleLimit: Int) { cycledTurns = turns }
                override suspend fun onMaxIterationsReached(turns: Int) { maxReachedTurns = turns }
            }
        )

        assertFalse(result.completed)
        assertEquals(AgentLoop.StopReason.CYCLING, result.reason)
        assertEquals(6, result.turns)            // three new signatures, then three stale ones
        assertEquals(6, cycledTurns)
        assertEquals(-1, maxReachedTurns)        // the step budget is never reached
        assertEquals(5, toolBatches)             // the aborting turn runs nothing
    }

    @Test
    fun givenANewSignatureAfterTwoStaleTurns_whenTheLoopRuns_thenTheCounterResets() = runTest {
        // A run that is still finding new things to do must not be aborted for revisiting one.
        val model = ScriptedModel(
            listOf(
                toolCall("read_file", "A.kt"),
                toolCall("read_file", "B.kt"),
                toolCall("read_file", "A.kt"),
                toolCall("read_file", "B.kt"),
                toolCall("read_file", "C.kt"),   // genuinely new: the counter goes back to zero
                toolCall("read_file", "A.kt"),
                toolCall("read_file", "B.kt"),
                toolCall("read_file", "A.kt"),
            )
        )
        val history = mutableListOf(ChatMessage(Role.USER, "read the sources"))

        val result = agentLoop(maxIterations = 16).run(
            history = history,
            generate = model::generate,
            executeTools = { listOf(ToolResult.success("ok")) }
        )

        assertEquals(AgentLoop.StopReason.CYCLING, result.reason)
        // Turn 5 would have been the third stale turn had the new call not reset the counter.
        assertEquals(8, result.turns)
    }

    @Test
    fun givenAFailedCallRepeatedIdentically_whenTheLoopRuns_thenTheRepeatGuardStillFiresFirst() = runTest {
        // Both guards count the same turns; the tighter one must win, or REPEATED never reports.
        val model = ScriptedModel(listOf(toolCall("list_files")))
        val history = mutableListOf(ChatMessage(Role.USER, "go"))
        var cycledTurns = -1

        val result = agentLoop(maxIterations = 16).run(
            history = history,
            generate = model::generate,
            executeTools = { listOf(ToolResult.failure("nope")) },
            events = object : AgentLoop.Events {
                override suspend fun onNoProgressCycle(turns: Int, staleLimit: Int) { cycledTurns = turns }
            }
        )

        assertEquals(AgentLoop.StopReason.REPEATED, result.reason)
        assertEquals(3, result.turns)
        assertEquals(-1, cycledTurns)
    }

    @Test
    fun givenALongRunThatKeepsIntroducingNewActions_whenTheLoopRuns_thenItNeverAbortsAsCycling() = runTest {
        // Signatures carry arguments, so reading twelve different files is twelve distinct actions.
        val model = ScriptedModel(
            (1..12).map { toolCall("read_file", "File$it.kt") } + "Here is the summary."
        )
        val history = mutableListOf(ChatMessage(Role.USER, "summarise the sources"))
        var cycledTurns = -1

        val result = agentLoop(maxIterations = 16).run(
            history = history,
            generate = model::generate,
            executeTools = { listOf(ToolResult.success("ok")) },
            events = object : AgentLoop.Events {
                override suspend fun onNoProgressCycle(turns: Int, staleLimit: Int) { cycledTurns = turns }
            }
        )

        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        assertEquals(13, result.turns)
        assertEquals("a productive run must never be reported as cycling", -1, cycledTurns)
    }

    @Test
    fun givenARotatingRunThatEndsByRepeatingASuccessfulBatch_whenBothGuardsWouldFire_thenCyclingWins() = runTest {
        // The last turn repeats a batch that succeeded, which alone reads as "the work is done".
        // After three turns of circling it is not done, and reporting COMPLETED would say nothing
        // to the user at all — so the cycling check is evaluated first.
        val model = ScriptedModel(
            listOf(
                toolCall("read_file", "A.kt"),
                toolCall("read_file", "B.kt"),
                toolCall("read_file", "A.kt"),
                toolCall("read_file", "B.kt"),
                toolCall("read_file", "B.kt"),
            )
        )
        val history = mutableListOf(ChatMessage(Role.USER, "go"))
        var repeatAfterSuccessTurn = -1
        var cycledTurns = -1

        val result = agentLoop(maxIterations = 16).run(
            history = history,
            generate = model::generate,
            executeTools = { listOf(ToolResult.success("ok")) },
            events = object : AgentLoop.Events {
                override suspend fun onRepeatAfterSuccess(turn: Int) { repeatAfterSuccessTurn = turn }
                override suspend fun onNoProgressCycle(turns: Int, staleLimit: Int) { cycledTurns = turns }
            }
        )

        assertEquals(AgentLoop.StopReason.CYCLING, result.reason)
        assertEquals(5, result.turns)
        assertEquals(5, cycledTurns)
        assertEquals("a circling run must not be reported as completed", -1, repeatAfterSuccessTurn)
    }

    @Test
    fun givenProseAfterATool_whenTheLoopRuns_thenItAsksToFinishAndEndsOnTheTerminalTool() = runTest {
        val model = ScriptedModel(listOf(toolCall("web_search"), "Here is the design…", respond))
        val history = mutableListOf(ChatMessage(Role.USER, "research, design, code"))
        var askedAt = 0
        var answer: String? = null

        val result = finishingLoop().run(
            history = history,
            generate = model::generate,
            executeTools = { listOf(ToolResult.success("results")) },
            events = object : AgentLoop.Events {
                override suspend fun onUnfinishedReply(turn: Int) {
                    askedAt = turn
                }

                override suspend fun onFinalAnswer(turn: Int, message: String) {
                    answer = message
                }
            }
        )

        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        assertEquals(3, result.turns)
        assertEquals(2, askedAt)
        assertEquals("Done.", answer)
        val ask = history[history.size - 2]
        assertEquals(Role.USER, ask.role)
        assertEquals(UNFINISHED, ask.content)
    }

    @Test
    fun givenProseTwiceAfterATool_whenTheLoopRuns_thenItAsksOnlyOnceAndStops() = runTest {
        val model = ScriptedModel(listOf(toolCall("web_search"), "Next, I will…", "Still prose."))
        var asks = 0

        val result = finishingLoop().run(
            history = mutableListOf(ChatMessage(Role.USER, "do it")),
            generate = model::generate,
            executeTools = { listOf(ToolResult.success("results")) },
            events = object : AgentLoop.Events {
                override suspend fun onUnfinishedReply(turn: Int) {
                    asks++
                }
            }
        )

        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        assertEquals(3, result.turns)
        assertEquals(1, asks)
    }

    @Test
    fun givenANewToolBatchAfterAnAsk_whenProseFollowsAgain_thenItAsksAgain() = runTest {
        val model = ScriptedModel(
            listOf(toolCall("web_search"), "prose", toolCall("read_file"), "prose", respond)
        )
        var asks = 0

        val result = finishingLoop().run(
            history = mutableListOf(ChatMessage(Role.USER, "do it")),
            generate = model::generate,
            executeTools = { listOf(ToolResult.success("ok")) },
            events = object : AgentLoop.Events {
                override suspend fun onUnfinishedReply(turn: Int) {
                    asks++
                }
            }
        )

        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        assertEquals(5, result.turns)
        assertEquals(2, asks)
    }

    @Test
    fun givenAnAnswerWithNoToolsRun_whenTheLoopRuns_thenItEndsWithoutAsking() = runTest {
        val model = ScriptedModel(listOf("Kotlin is a language."))
        var asked = false

        val result = finishingLoop().run(
            history = mutableListOf(ChatMessage(Role.USER, "what is kotlin")),
            generate = model::generate,
            executeTools = { emptyList() },
            events = object : AgentLoop.Events {
                override suspend fun onUnfinishedReply(turn: Int) {
                    asked = true
                }
            }
        )

        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        assertEquals(1, result.turns)
        assertFalse(asked)
    }

    @Test
    fun givenAFailedToolThenProseTwice_whenTheLoopRuns_thenItIsAbandonedAfterTheAsk() = runTest {
        val model = ScriptedModel(listOf(toolCall("open_file"), "It failed.", "I give up."))

        val result = finishingLoop().run(
            history = mutableListOf(ChatMessage(Role.USER, "open nope")),
            generate = model::generate,
            executeTools = { listOf(ToolResult.failure("File not found")) },
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(3, result.turns)
    }

    @Test
    fun givenARequiredTool_whenTheModelAnswersWithoutIt_thenItIsAskedOnceAndTheRunContinues() = runTest {
        val model = ScriptedModel(listOf("Looks correct and modern.", toolCall("web_search"), respond))
        val tools = ToolRecorder()
        val skipped = mutableListOf<String>()
        val history = mutableListOf(ChatMessage(Role.USER, "review this"))

        val result = verifyingLoop().run(
            history = history,
            generate = model::generate,
            executeTools = tools::execute,
            requiredTool = "web_search",
            events = object : AgentLoop.Events {
                override suspend fun onRequiredToolSkipped(turn: Int, tool: String) { skipped += tool }
            },
        )

        assertTrue(result.completed)
        assertEquals(3, result.turns)
        assertEquals(listOf("web_search"), skipped)
        assertEquals(listOf("web_search"), tools.names)
        assertEquals("$REQUIRED web_search", history[2].content)
    }

    @Test
    fun givenARequiredTool_whenTheModelAnswersThroughTheTerminalToolFirst_thenItIsAskedForTheTool() = runTest {
        val model = ScriptedModel(listOf(respond, toolCall("web_search"), respond))
        val tools = ToolRecorder()
        var finalAnswers = 0

        val result = verifyingLoop().run(
            history = mutableListOf(ChatMessage(Role.USER, "is this deprecated?")),
            generate = model::generate,
            executeTools = tools::execute,
            requiredTool = "web_search",
            events = object : AgentLoop.Events {
                override suspend fun onFinalAnswer(turn: Int, message: String) { finalAnswers++ }
            },
        )

        assertTrue(result.completed)
        assertEquals(listOf("web_search"), tools.names)
        assertEquals(1, finalAnswers)
    }

    @Test
    fun givenARequiredTool_whenTheModelCallsItFirst_thenItIsNeverAskedFor() = runTest {
        val model = ScriptedModel(listOf(toolCall("web_search"), "Here is the review.", respond))
        var skipped = 0

        val result = verifyingLoop().run(
            history = mutableListOf(ChatMessage(Role.USER, "review this")),
            generate = model::generate,
            executeTools = ToolRecorder()::execute,
            requiredTool = "web_search",
            events = object : AgentLoop.Events {
                override suspend fun onRequiredToolSkipped(turn: Int, tool: String) { skipped++ }
            },
        )

        assertTrue(result.completed)
        assertEquals(0, skipped)
    }

    @Test
    fun givenARequiredTool_whenTheModelNeverCallsIt_thenItIsAskedOnlyOnceAndTheRunEnds() = runTest {
        val model = ScriptedModel(listOf("Looks fine.", "Still looks fine."))
        val tools = ToolRecorder()

        val result = verifyingLoop().run(
            history = mutableListOf(ChatMessage(Role.USER, "review this")),
            generate = model::generate,
            executeTools = tools::execute,
            requiredTool = "web_search",
        )

        assertTrue(result.completed)
        assertEquals(2, result.turns)
        assertTrue(tools.names.isEmpty())
    }

    @Test
    fun givenNoRequiredTool_whenTheModelAnswersDirectly_thenTheRunEndsOnThatAnswer() = runTest {
        val model = ScriptedModel(listOf("Hello!"))

        val result = verifyingLoop().run(
            history = mutableListOf(ChatMessage(Role.USER, "hi")),
            generate = model::generate,
            executeTools = ToolRecorder()::execute,
        )

        assertTrue(result.completed)
        assertEquals(1, result.turns)
    }

    @Test
    fun givenALooselyNamedWebSearch_whenItsResultIsFormatted_thenTheWebToolsLargerCapApplies() = runTest {
        val model = ScriptedModel(listOf(toolCall("Web_Search"), "Done."))
        val history = mutableListOf(ChatMessage(Role.USER, "search the docs"))
        val executed = mutableListOf<String>()

        agentLoop().run(
            history = history,
            generate = model::generate,
            executeTools = { calls ->
                executed += calls.map { it.name }
                calls.map { ToolResult.success("Searched", "x".repeat(5000) + "THE SOURCES") }
            },
            canonicalName = { name -> if (name.equals("web_search", true)) "web_search" else name },
        )

        // Under the emitted name the default 4000-character cap kept the start and cut the sources.
        assertEquals(listOf("web_search"), executed)
        val results = history.last { it.role == Role.USER }.content
        assertTrue(results.contains("[web_search]"))
        assertTrue(results.contains("THE SOURCES"))
    }

    /** [finishingLoop], also telling a run that answers over a failed file change it was not made. */
    private fun writingLoop(maxIterations: Int = AgentLoop.DEFAULT_MAX_ITERATIONS) = AgentLoop(
        formatToolResults = ToolResultsPrompt({ shippedConfig }, "respond"),
        maxIterations = maxIterations,
        terminalTool = "respond",
        unfinishedTurn = { UNFINISHED },
        unappliedWriteTurn = { UNAPPLIED },
    )

    /**
     * Runs [loop] with `edit_file` as the one tool that writes files and `run_shell_command` as one
     * that changes the project without writing a file; results come from [outcomes]. A call's file
     * is its `path` argument unless [writtenFilesOf] says otherwise, and its change is the call
     * itself unless [changeOf] says otherwise. A success, or a failure that may be a made repeat,
     * reports the file [resolvedFileOf] resolves its call to, as the real file-writing tools do.
     */
    private suspend fun runWriting(
        replies: List<String>,
        outcomes: Map<String, List<ToolResult>>,
        loop: AgentLoop = writingLoop(),
        writtenFilesOf: ((ToolCall) -> Set<String>)? = null,
        changeOf: (ToolCall) -> Any = { it },
        resolvedFileOf: (ToolCall) -> String? = { it.args["path"]?.toString() },
        requiredTool: String? = null,
    ): Triple<AgentLoop.Result, MutableList<ChatMessage>, List<String>> {
        val model = ScriptedModel(replies)
        val used = mutableMapOf<String, Int>()
        val events = mutableListOf<String>()
        val history = mutableListOf(ChatMessage(Role.USER, "change the app name"))
        val pathsOf = { call: ToolCall -> setOfNotNull(call.args["path"]?.toString()) }
        val result = loop.run(
            history = history,
            generate = model::generate,
            executeTools = { calls ->
                calls.map { call ->
                    val n = used.getOrDefault(call.name, 0)
                    used[call.name] = n + 1
                    outcomes.getValue(call.name).let { it.getOrElse(n) { _ -> it.last() } }
                        .let { if (it.success || it.alreadyMade || it.madeIfUnchanged) it.copy(file = resolvedFileOf(call)) else it }
                }
            },
            pathsOf = pathsOf,
            requiredTool = requiredTool,
            changesPaths = { it.name == "edit_file" || it.name == "run_shell_command" },
            writesFiles = { it.name == "edit_file" },
            writtenFilesOf = writtenFilesOf ?: pathsOf,
            changeOf = changeOf,
            events = object : AgentLoop.Events {
                override suspend fun onUnappliedWriteAnswer(turn: Int) { events += "unapplied" }
                override suspend fun onFinalAnswer(turn: Int, message: String) { events += "final" }
                override suspend fun onChangeNotMade(turn: Int) { events += "not-made" }
                override suspend fun onUnfinishedReply(turn: Int) { events += "unfinished" }
                override suspend fun onRepeatAfterSuccess(turn: Int) { events += "assumed-complete" }
                override suspend fun onRepeatAfterSuccessRetry(turn: Int) { events += "repeat-retry" }
                override suspend fun onMaxIterationsReached(turns: Int) { events += "max" }
                override suspend fun onUnparsedReply(turn: Int, reason: ToolCallExtractor.UnparsedReply) {
                    events += "unparsed"
                }
            },
        )
        return Triple(result, history, events)
    }

    /** An `edit_file` call on [path] replacing [old]; two on one path with different [old] are two changes. */
    private fun edit(path: String, old: String) =
        """<tool_call>{"tool":"edit_file","args":{"path":"$path","old_string":"$old"}}</tool_call>"""

    private val failedEdit = ToolResult.failure("old_string not found")
    private val appliedEdit = ToolResult.success("edited")
    private val madeEdit = ToolResult(false, "old_string not found", madeIfUnchanged = true)

    @Test
    fun givenAnAnswerOverAFailedEdit_whenTheModelThenEditsSuccessfully_thenItIsToldOnceAndCompletes() = runTest {
        val (result, history, events) = runWriting(
            listOf(toolCall("edit_file"), respond, toolCall("edit_file"), respond),
            mapOf("edit_file" to listOf(failedEdit, appliedEdit)),
        )

        assertTrue(result.completed)
        assertEquals(listOf("unapplied", "final"), events)
        assertEquals(1, history.count { it.content == UNAPPLIED })
    }

    @Test
    fun givenAnAnswerOverAFailedEdit_whenTheModelAnswersAgainWithoutEditing_thenTheRunIsAbandonedNotCompleted() = runTest {
        val (result, _, events) = runWriting(
            listOf(toolCall("edit_file"), respond, respond),
            mapOf("edit_file" to listOf(failedEdit)),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenAnAnswerOverAFailedEdit_whenTheModelRereadsTheFileItJustReadAsTold_thenItCanStillRedoTheChange() = runTest {
        // The warning asks for a read; the same read the run had just taken must not end it as done.
        val (result, _, events) = runWriting(
            listOf(edit("a", "guess"), toolCall("read_file", "a"), respond, toolCall("read_file", "a"), edit("a", "real"), respond),
            mapOf("edit_file" to listOf(failedEdit, appliedEdit), "read_file" to listOf(ToolResult.success("lines"))),
        )

        assertTrue(result.completed)
        assertEquals(listOf("unapplied", "final"), events)
    }

    @Test
    fun givenAnAnswerOverAFailedEdit_whenTheModelOnlyRepeatsALookAfterTheWarning_thenTheRunIsAbandonedNotAssumedComplete() = runTest {
        // Seen on a device: told the edit failed, the model re-read the file, and the repeat-after-
        // success rule then ended the run as COMPLETED with its false "changed" answer standing.
        val (result, _, events) = runWriting(
            listOf(edit("a", "guess"), toolCall("read_file", "a"), respond, toolCall("read_file", "a"), toolCall("read_file", "a")),
            mapOf("edit_file" to listOf(failedEdit), "read_file" to listOf(ToolResult.success("lines"))),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenAnEditTheUserDenied_whenTheModelAnswers_thenItIsNotToldTheChangeFailed() = runTest {
        val (result, _, events) = runWriting(
            listOf(toolCall("edit_file"), respond),
            mapOf("edit_file" to listOf(ToolResult.denied("User denied permission"))),
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAFailedReadOnlyCall_whenTheModelAnswers_thenItIsNotToldAChangeFailed() = runTest {
        val (result, _, events) = runWriting(
            listOf(toolCall("read_file"), respond),
            mapOf("read_file" to listOf(ToolResult.failure("no such file"))),
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAFailedEditFollowedByASuccessfulOneOnTheSameFile_whenTheModelAnswers_thenNothingIsOutstanding() = runTest {
        val (result, _, events) = runWriting(
            listOf(toolCall("edit_file", "a"), toolCall("edit_file", "a"), respond),
            mapOf("edit_file" to listOf(failedEdit, appliedEdit)),
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAFailedEditAndASuccessfulOneOnAnotherFileInOneBatch_whenTheModelAnswers_thenItIsToldTheChangeWasNotMade() = runTest {
        // One run-wide flag let the second file's success hide the first file's failure.
        val (result, _, events) = runWriting(
            listOf(toolCall("edit_file", "a") + toolCall("edit_file", "b"), respond, respond),
            mapOf("edit_file" to listOf(failedEdit, appliedEdit)),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenAWarnedFailureThatWasRedone_whenALaterEditFailsAndTheModelAnswers_thenItIsWarnedAgain() = runTest {
        val (result, _, events) = runWriting(
            listOf(toolCall("edit_file", "a"), respond, toolCall("edit_file", "a"), toolCall("edit_file", "b"), respond, respond),
            mapOf("edit_file" to listOf(failedEdit, appliedEdit, failedEdit)),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "unapplied", "not-made"), events)
    }

    @Test
    fun givenAFailedEdit_whenTheModelAnswersInProse_thenItIsToldTheChangeWasNotMade() = runTest {
        val (result, history, events) = runWriting(
            listOf(toolCall("edit_file", "a"), toolCall("read_file", "a"), "I renamed the app.", "I renamed the app."),
            mapOf("edit_file" to listOf(failedEdit), "read_file" to listOf(ToolResult.success("lines"))),
        )

        // Told, then asked to carry on, and still only talking: the change was not made.
        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "unfinished", "not-made"), events)
        assertEquals(1, history.count { it.content == UNAPPLIED })
    }

    @Test
    fun givenAFailedShellCommand_whenTheModelAnswers_thenItIsNotToldAFileChangeFailed() = runTest {
        val (result, _, events) = runWriting(
            listOf(toolCall("run_shell_command"), respond),
            mapOf("run_shell_command" to listOf(ToolResult.failure("command did not start"))),
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAFailedEditThenADeniedRetry_whenTheModelAnswers_thenItIsNotSentBackToTheChangeTheUserDenied() = runTest {
        val (result, _, events) = runWriting(
            listOf(toolCall("edit_file", "a"), toolCall("edit_file", "a"), respond),
            mapOf("edit_file" to listOf(failedEdit, ToolResult.denied("User denied permission"))),
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAFailedEdit_whenTheModelOnlyReadsTheFileThroughTheShell_thenItIsStillToldTheChangeWasNotMade() = runTest {
        val (result, _, events) = runWriting(
            listOf(toolCall("edit_file", "a"), toolCall("run_shell_command"), respond, respond),
            mapOf("edit_file" to listOf(failedEdit), "run_shell_command" to listOf(ToolResult.success("<strings>"))),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenAFailedEditRetriedUnderThePathItWasCorrectedTo_whenTheModelAnswers_thenNothingIsOutstanding() = runTest {
        // "Main.kt" was corrected to app/Main.kt and failed; the retry used the path the rejection showed.
        val files = mapOf("Main.kt" to "/p/app/Main.kt", "app/Main.kt" to "/p/app/Main.kt")
        val (result, _, events) = runWriting(
            listOf(edit("Main.kt", "guess"), edit("app/Main.kt", "real"), respond),
            mapOf("edit_file" to listOf(failedEdit, appliedEdit)),
            writtenFilesOf = { call -> setOfNotNull(files[call.args["path"]]) },
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAFailedEditOnAPathNamingNoFile_whenAFileOfThatNameIsWritten_thenNothingIsOutstanding() = runTest {
        // "File does not exist: src/Main.kt — did you mean ...": only the name can key that failure.
        val files = mapOf("src/Main.kt" to "Main.kt", "app/src/Main.kt" to "/p/app/src/Main.kt")
        val (result, _, events) = runWriting(
            listOf(edit("src/Main.kt", "guess"), edit("app/src/Main.kt", "real"), respond),
            mapOf("edit_file" to listOf(failedEdit, appliedEdit)),
            writtenFilesOf = { call -> setOfNotNull(files[call.args["path"]]) },
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAFailedEditOnOneFile_whenAnotherFileOfTheSameNameIsWritten_thenItIsStillOutstanding() = runTest {
        val files = mapOf(
            "values/strings.xml" to "/p/values/strings.xml",
            "values-es/strings.xml" to "/p/values-es/strings.xml",
        )
        val (result, _, events) = runWriting(
            listOf(edit("values/strings.xml", "guess"), edit("values-es/strings.xml", "real"), respond, respond),
            mapOf("edit_file" to listOf(failedEdit, appliedEdit)),
            writtenFilesOf = { call -> setOfNotNull(files[call.args["path"]]) },
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenAnEditTheUserCorrected_whenTheModelWritesAnotherFileAndAnswers_thenItIsNotToldTheChangeFailed() = runTest {
        // A correction never ran the tool: the user steered it. A timeout is a plain failure.
        val (result, _, events) = runWriting(
            listOf(edit("Foo.kt", "x"), edit("Bar.kt", "x"), respond),
            mapOf("edit_file" to listOf(ToolResult.notApproved("put it in Bar.kt"), appliedEdit)),
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAFailedEditAndAnotherEditToTheSameFileThatAppliedInOneBatch_whenTheModelAnswers_thenItIsToldTheChangeWasNotMade() = runTest {
        // A rename's import line failed and its call site applied: the success is another change, not the redo.
        val (result, _, events) = runWriting(
            listOf(edit("a", "import foo") + edit("a", "foo()"), respond, respond),
            mapOf("edit_file" to listOf(failedEdit, appliedEdit)),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenTheSameEditTwiceInOneBatch_whenTheSecondFailsBecauseTheFirstApplied_thenNothingIsOutstanding() = runTest {
        val (result, _, events) = runWriting(
            listOf(edit("a", "foo()") + edit("a", "foo()"), respond),
            mapOf("edit_file" to listOf(appliedEdit, madeEdit)),
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAnEditThatApplied_whenTheModelIssuesItAgainAfterALook_thenTheRepeatFailingIsNotAChangeNotMade() = runTest {
        // The repeat finds no old_string because the first call replaced it, and finds new_string.
        val (result, _, events) = runWriting(
            listOf(edit("a", "foo()"), toolCall("read_file", "a"), edit("a", "foo()"), respond),
            mapOf("edit_file" to listOf(appliedEdit, madeEdit), "read_file" to listOf(ToolResult.success("lines"))),
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAnEditThatApplied_whenAnotherWriteToItsFileCameAfter_thenTheRepeatFailingIsAChangeNotMade() = runTest {
        // The second write may have put foo() back in a form the repeat cannot find, or changed what
        // foo() became; the file cannot tell which, so the run is sent to look.
        val (result, _, events) = runWriting(
            listOf(edit("a", "foo()"), edit("a", "bar()"), edit("a", "foo()"), respond, respond),
            mapOf("edit_file" to listOf(appliedEdit, appliedEdit, madeEdit)),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenAnEditRedoneAfterAnotherWriteToItsFile_whenItIsRepeatedAfterALook_thenTheRepeatIsTakenForMade() = runTest {
        // The redo is the change's latest success; only writes since that one count.
        val (result, _, events) = runWriting(
            listOf(edit("a", "foo()"), edit("a", "bar()"), edit("a", "foo()"), toolCall("read_file", "a"), edit("a", "foo()"), respond),
            mapOf(
                "edit_file" to listOf(appliedEdit, appliedEdit, appliedEdit, madeEdit),
                "read_file" to listOf(ToolResult.success("lines")),
            ),
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAnEditThatApplied_whenAShellCommandRanAfter_thenTheRepeatFailingIsAChangeNotMade() = runTest {
        // A command can write any file.
        val (result, _, events) = runWriting(
            listOf(edit("a", "foo()"), toolCall("run_shell_command"), edit("a", "foo()"), respond, respond),
            mapOf("edit_file" to listOf(appliedEdit, madeEdit), "run_shell_command" to listOf(ToolResult.success("ok"))),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenAWriteThatNamedNoFile_whenARepeatFailsAfterIt_thenTheRepeatIsAChangeNotMade() = runTest {
        val (result, _, events) = runWriting(
            listOf(edit("a", "foo()"), edit("b", "x"), edit("a", "foo()"), respond, respond),
            mapOf("edit_file" to listOf(appliedEdit, appliedEdit, madeEdit)),
            resolvedFileOf = { call -> call.args["path"]?.toString()?.takeIf { it != "b" } },
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenAnEditThatApplied_whenItsRepeatFailsForAnotherReason_thenItIsAChangeNotMade() = runTest {
        // Only a look came between, but an unreadable file is not a change in place.
        val (result, _, events) = runWriting(
            listOf(edit("a", "foo()"), toolCall("read_file", "a"), edit("a", "foo()"), respond, respond),
            mapOf(
                "edit_file" to listOf(appliedEdit, ToolResult.failure("Cannot read file: a").copy(file = "a")),
                "read_file" to listOf(ToolResult.success("lines")),
            ),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenAWriteWhoseChangeStaysWhateverCameAfter_whenItsRepeatFails_thenItIsNotAChangeNotMade() = runTest {
        // A create's file, once made, is there whatever is written to it since.
        val (result, _, events) = runWriting(
            listOf(edit("a", "foo()"), edit("a", "bar()"), edit("a", "foo()"), respond),
            mapOf("edit_file" to listOf(appliedEdit, appliedEdit, ToolResult(false, "exists", alreadyMade = true))),
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenAnEditThatApplied_whenALaterWritePutItsOldTextBackInAnotherForm_thenTheRepeatFailingIsAChangeNotMade() = runTest {
        // Hello became Hi; a rewrite from a stale read put Hello back with other indentation, so the
        // repeat finds neither its old_string nor its new_string. The title still says Hello.
        val (result, _, events) = runWriting(
            listOf(edit("a", "Hello"), edit("a", "subtitle"), edit("a", "Hello"), respond, respond),
            mapOf("edit_file" to listOf(appliedEdit, appliedEdit, madeEdit)),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenAFirstEditFailing_whenTheFileHappensToShowItsNewText_thenItIsAChangeNotMade() = runTest {
        // Only a repeat of a change that worked can have failed because it was made.
        val (result, _, events) = runWriting(
            listOf(edit("a", "guess"), respond, respond),
            mapOf("edit_file" to listOf(madeEdit)),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenAnEditThatApplied_whenItsRepeatSpellsThePathAnotherWay_thenTheRepeatFailingIsNotAChangeNotMade() = runTest {
        // The tool resolves both spellings to one file and reports it; the change is the rest of the call.
        val files = mapOf("strings.xml" to "/p/values/strings.xml", "app/values/strings.xml" to "/p/values/strings.xml")
        val (result, _, events) = runWriting(
            listOf(edit("strings.xml", "Old"), edit("app/values/strings.xml", "Old"), respond),
            mapOf("edit_file" to listOf(appliedEdit, madeEdit)),
            changeOf = { call -> call.args - "path" },
            resolvedFileOf = { call -> files[call.args["path"]] },
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenTheSameChangeMadeToAnotherFile_whenItsRepeatFailsAsAlreadyMade_thenItIsAChangeNotMade() = runTest {
        val (result, _, events) = runWriting(
            listOf(edit("values/strings.xml", "Old"), edit("values-es/strings.xml", "Old"), respond, respond),
            mapOf("edit_file" to listOf(appliedEdit, madeEdit)),
            changeOf = { call -> call.args - "path" },
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenEditsThatApplied_whenRepeatsFailAsAlreadyMade_thenEachChangeIsKeyedOnceWhenItWorked() = runTest {
        // Keying a success can walk the project; keyed again at every later failure, it was once a
        // walk per earlier success per failure, and its file could have changed meaning meanwhile.
        var keyed = 0
        val (result, _, _) = runWriting(
            listOf(edit("a", "1"), edit("b", "2"), edit("c", "3"), edit("a", "1"), edit("b", "2"), respond),
            mapOf("edit_file" to listOf(appliedEdit, appliedEdit, appliedEdit, madeEdit, madeEdit)),
            changeOf = { call -> keyed++; call },
        )

        assertTrue(result.completed)
        assertEquals(5, keyed)
    }

    @Test
    fun givenAnEditThatApplied_whenAFileOfTheSameNameElsewhereWasWrittenAfter_thenTheRepeatFailingIsNotAChangeNotMade() = runTest {
        // Two files share a bare name; neither is the other, whatever the second write did.
        val (result, _, events) = runWriting(
            listOf(
                edit("app/src/main/res/values/strings.xml", "Old"),
                edit("app/src/main/res/values-es/strings.xml", "Viejo"),
                edit("app/src/main/res/values/strings.xml", "Old"),
                respond,
            ),
            mapOf("edit_file" to listOf(appliedEdit, appliedEdit, madeEdit)),
        )

        assertTrue(result.completed)
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenTheCheckIsOff_whenAnEditFails_thenItsFileIsNotLookedUp() = runTest {
        var lookups = 0
        val (result, _, _) = runWriting(
            listOf(edit("a", "x"), respond),
            mapOf("edit_file" to listOf(failedEdit)),
            loop = AgentLoop(
                formatToolResults = ToolResultsPrompt({ shippedConfig }, "respond"),
                terminalTool = "respond",
            ),
            writtenFilesOf = { call -> lookups++; setOf(call.args["path"].toString()) },
        )

        assertTrue(result.completed)
        assertEquals(0, lookups)
    }

    @Test
    fun givenAFailedCallNamingNoFile_whenACallOnAPathWithNoFileNameIsCorrected_thenItIsStillOutstanding() = runTest {
        // `app/` has an empty bare name, which is the key of the call that named no file.
        val (result, _, events) = runWriting(
            listOf(toolCall("edit_file"), edit("app/", "x"), respond, respond),
            mapOf("edit_file" to listOf(failedEdit, ToolResult.notApproved("revise it"))),
        )

        assertEquals(AgentLoop.StopReason.ABANDONED, result.reason)
        assertEquals(listOf("unapplied", "not-made"), events)
    }

    @Test
    fun givenNothingOutstanding_whenWritesSucceed_thenTheirFilesAreNotLookedUp() = runTest {
        // Keying an edit given a bare name walks the whole project.
        var lookups = 0
        val (result, _, _) = runWriting(
            listOf(edit("a", "x"), edit("b", "y"), respond),
            mapOf("edit_file" to listOf(appliedEdit)),
            writtenFilesOf = { call -> lookups++; setOf(call.args["path"].toString()) },
        )

        assertTrue(result.completed)
        assertEquals(0, lookups)
    }

    @Test
    fun givenAWarnedFailure_whenTheModelSaysInProseHowItWillRedoIt_thenItIsAskedToCarryOnAndCanFinish() = runTest {
        val (result, _, events) = runWriting(
            listOf(edit("a", "guess"), respond, "I will now replace the line.", edit("a", "real"), respond),
            mapOf("edit_file" to listOf(failedEdit, appliedEdit)),
        )

        assertTrue(result.completed)
        assertEquals(listOf("unapplied", "unfinished", "final"), events)
    }

    @Test
    fun givenAFailedEditThenARepeatedLook_whenTheRunWasNotYetWarned_thenItIsWarnedAndCanStillRedoTheChange() = runTest {
        val (result, _, events) = runWriting(
            listOf(edit("a", "guess"), toolCall("read_file", "a"), toolCall("read_file", "a"), edit("a", "real"), respond),
            mapOf("edit_file" to listOf(failedEdit, appliedEdit), "read_file" to listOf(ToolResult.success("lines"))),
        )

        assertTrue(result.completed)
        assertEquals(listOf("unapplied", "final"), events)
    }

    @Test
    fun givenNoUnappliedWriteTurn_whenAFailedEditIsFollowedByARepeatedLook_thenTheRunEndsAsWithoutTheCheck() = runTest {
        val (result, _, events) = runWriting(
            listOf(edit("a", "guess"), toolCall("read_file", "a"), toolCall("read_file", "a")),
            mapOf("edit_file" to listOf(failedEdit), "read_file" to listOf(ToolResult.success("lines"))),
            loop = finishingLoop(),
        )

        assertTrue(result.completed)
        assertEquals(listOf("assumed-complete"), events)
    }

    @Test
    fun givenAFailedEdit_whenTheRunRunsOutOfSteps_thenTheUserIsToldTheChangeWasNotMade() = runTest {
        val (result, _, events) = runWriting(
            listOf(edit("a", "guess"), toolCall("read_file", "b"), toolCall("read_file", "c")),
            mapOf("edit_file" to listOf(failedEdit), "read_file" to listOf(ToolResult.success("lines"))),
            loop = writingLoop(maxIterations = 3),
        )

        assertEquals(AgentLoop.StopReason.MAX_ITERATIONS, result.reason)
        assertEquals(listOf("max", "not-made"), events)
    }

    @Test
    fun givenAFailedEdit_whenTheNextReplyCannotBeParsed_thenTheUserIsToldTheChangeWasNotMade() = runTest {
        val (result, _, events) = runWriting(
            listOf(
                edit("a", "guess"),
                """<tool_call>{"tool":"edit_file","args":{"new_string":"<View a="b"/>"}}</tool_call>""",
            ),
            mapOf("edit_file" to listOf(failedEdit)),
        )

        assertEquals(AgentLoop.StopReason.UNPARSABLE, result.reason)
        assertEquals(listOf("unparsed", "not-made"), events)
    }

    /** [finishingLoop], also giving a run that repeats a successful batch one turn to answer. */
    private fun repeatAwareLoop() = AgentLoop(
        formatToolResults = ToolResultsPrompt({ shippedConfig }, "respond"),
        terminalTool = "respond",
        unfinishedTurn = { UNFINISHED },
        repeatedAfterSuccessTurn = { REPEATED },
        requiredToolTurn = { tool -> "$REQUIRED $tool" },
    )

    @Test
    fun givenAReadRepeatedAfterSuccess_whenTheLoopRuns_thenItIsToldToAnswerWithoutRerunningAndTheAnswerIsFinal() = runTest {
        val (result, history, events) = runWriting(
            listOf(toolCall("read_file", "a"), toolCall("read_file", "a"), respond),
            mapOf("read_file" to listOf(ToolResult.success("lines"))),
            loop = repeatAwareLoop(),
        )

        assertTrue(result.completed)
        assertEquals(3, result.turns)
        assertEquals(listOf("repeat-retry", "final"), events)
        assertEquals(REPEATED, history.last { it.role == Role.USER }.content)
        // One result block only: the repeated batch was not run again.
        assertEquals(1, history.count { it.role == Role.USER && it.content.contains("[read_file]") })
    }

    @Test
    fun givenAReadRepeatedAfterSuccess_whenTheNextTurnAnswersInProse_thenThatProseEndsTheRun() = runTest {
        val (result, history, events) = runWriting(
            listOf(toolCall("read_file", "a"), toolCall("read_file", "a"), "Two databases."),
            mapOf("read_file" to listOf(ToolResult.success("lines"))),
            loop = repeatAwareLoop(),
        )

        assertTrue(result.completed)
        assertEquals(3, result.turns)
        assertEquals(listOf("repeat-retry"), events)
        assertEquals("Two databases.", history.last().content)
    }

    @Test
    fun givenARepeatedReadSentWithRespond_whenTheLoopRuns_thenTheRespondIsTheAnswerAndTheRepeatIsNotRun() = runTest {
        val (result, history, events) = runWriting(
            listOf(toolCall("read_file", "a"), toolCall("read_file", "a") + respond),
            mapOf("read_file" to listOf(ToolResult.success("lines"))),
            loop = repeatAwareLoop(),
        )

        assertTrue(result.completed)
        assertEquals(AgentLoop.StopReason.COMPLETED, result.reason)
        assertEquals(2, result.turns)
        // The answer ends the run: no repeat turn is sent, and no "repeated" notice is raised.
        assertEquals(listOf("final"), events)
        assertEquals(0, history.count { it.content == REPEATED })
        assertEquals(1, history.count { it.role == Role.USER && it.content.contains("[read_file]") })
    }

    @Test
    fun givenAReadRepeatedTwice_whenTheLoopRuns_thenItEndsAfterTheExtraTurnWithTheRepeatEvent() = runTest {
        val (result, _, events) = runWriting(
            listOf(toolCall("read_file", "a"), toolCall("read_file", "a"), toolCall("read_file", "a")),
            mapOf("read_file" to listOf(ToolResult.success("lines"))),
            loop = repeatAwareLoop(),
        )

        assertTrue(result.completed)
        assertEquals(3, result.turns)
        assertEquals(listOf("repeat-retry", "assumed-complete"), events)
    }

    @Test
    fun givenAWriteRepeatedAfterSuccess_whenTheModelRepeatsAgain_thenItEndsAfterOneExtraTurnRatherThanLooping() = runTest {
        val (result, _, events) = runWriting(
            listOf(edit("a", "x"), edit("a", "x"), edit("a", "x"), edit("a", "x")),
            mapOf("edit_file" to listOf(appliedEdit)),
            loop = repeatAwareLoop(),
        )

        assertTrue(result.completed)
        assertEquals(3, result.turns)
        assertEquals(listOf("repeat-retry", "assumed-complete"), events)
    }

    @Test
    fun givenNoRepeatTurn_whenAReadIsRepeatedAfterSuccess_thenItEndsAtOnceWithTheRepeatEvent() = runTest {
        val (result, _, events) = runWriting(
            listOf(toolCall("read_file", "a"), toolCall("read_file", "a")),
            mapOf("read_file" to listOf(ToolResult.success("lines"))),
            loop = finishingLoop(),
        )

        assertTrue(result.completed)
        assertEquals(2, result.turns)
        assertEquals(listOf("assumed-complete"), events)
    }

    @Test
    fun givenARequiredToolPending_whenARepeatIsSentWithRespond_thenTheRunIsRedirectedToTheToolInsteadOfFinishing() = runTest {
        val (result, history, events) = runWriting(
            listOf(
                toolCall("read_file", "a"),
                toolCall("read_file", "a") + respond,
                toolCall("web_search"),
                respond,
            ),
            mapOf("read_file" to listOf(ToolResult.success("lines")), "web_search" to listOf(ToolResult.success("hits"))),
            loop = repeatAwareLoop(),
            requiredTool = "web_search",
        )

        assertTrue(result.completed)
        assertEquals(4, result.turns)
        assertEquals(1, history.count { it.content == "$REQUIRED web_search" })
        assertEquals(1, history.count { it.role == Role.USER && it.content.contains("[web_search]") })
        // Only the final respond ends the run; the repeat's respond did not.
        assertEquals(listOf("final"), events)
    }

    @Test
    fun givenARepeatAnsweredByADifferentSuccessfulCall_whenItIsRepeatedAgain_thenItGetsTheExtraTurnAgain() = runTest {
        val (result, history, events) = runWriting(
            listOf(
                toolCall("read_file", "a"), toolCall("read_file", "a"),
                toolCall("read_file", "b"), toolCall("read_file", "b"),
                respond,
            ),
            mapOf("read_file" to listOf(ToolResult.success("lines"))),
            loop = repeatAwareLoop(),
        )

        assertTrue(result.completed)
        assertEquals(5, result.turns)
        assertEquals(listOf("repeat-retry", "repeat-retry", "final"), events)
        assertEquals(2, history.count { it.content == REPEATED })
    }

    @Test
    fun givenAModelAlternatingBetweenTwoRepeatedCalls_whenTheExtraTurnIsRearmed_thenTheRunStillEndsAsCycling() = runTest {
        val a = toolCall("read_file", "a")
        val b = toolCall("read_file", "b")
        val (result, _, events) = runWriting(
            listOf(a, a, b, b, a, a, b, b, a, a, b, b),
            mapOf("read_file" to listOf(ToolResult.success("lines"))),
            loop = repeatAwareLoop(),
        )

        assertEquals(AgentLoop.StopReason.CYCLING, result.reason)
        assertTrue(result.turns < 12)
        assertEquals(listOf("repeat-retry", "repeat-retry"), events.filter { it == "repeat-retry" })
    }

    @Test
    fun theShippedRepeatTurnNamesTheTerminalToolAndRendersCleanly() {
        val text = ToolResultsPrompt.renderRepeatedAfterSuccess(shippedConfig, "respond")
        assertTrue(text, text.contains("\"respond\""))
        assertTrue(text, text.contains("already succeeded"))
        assertTrue(text, text.contains("were not run again"))
        assertTrue(text, text.contains("make a different call, not the same one again"))
        assertFalse(text, text.contains("Do not call that tool again"))
    }

    private companion object {
        const val REPEATED = "you repeated it, answer now"
        const val UNFINISHED = "finish or carry on"
        const val UNAPPLIED = "the change was not made"
        const val REQUIRED = "call first:"
    }
}
