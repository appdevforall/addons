package org.appdevforall.codeonthego.plugins.aicore.tool

import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage.Role

/**
 * The agentic tool-loop: each turn renders the transcript into a prompt, generates a
 * reply, and runs any tool calls, looping until the model stops or a limit is hit.
 * Free of Android/coroutine/UI deps so it unit-tests with plain fakes; knows no wording.
 *
 * @param formatToolResults words each batch's results, one body per call: a call with a native id
 *   gets its body as a [ChatMessage.toolResult], the rest go together as the next user turn.
 * @param notRunResult words the result of a natively reported call that did not run, such as the
 *   terminal tool called beside others: a provider refuses a call left without a result. Receives
 *   the tool's name.
 * @param unfinishedTurn words the turn sent when a run that has used tools ends a reply without
 *   [terminalTool]; null ends the run on that reply instead.
 * @param repeatedAfterSuccessTurn words the turn sent when a run re-issues the batch it has just
 *   run successfully, asking it to answer the user instead. Sent at most once (twice for a run that
 *   `asksTwiceToAnswer`) until a different batch succeeds, then again for a later repeat. Null sends
 *   none, so such a repeat ends the run at once, through [Events.onRepeatAfterSuccess]. Natively reported calls get it as each one's
 *   result instead of as a user turn.
 * @param requiredToolTurn words the turn sent when a run told to call a tool first tries to finish
 *   without it; receives the tool's name. Null never asks.
 * @param unappliedWriteTurn words the turn sent when a run answers while a file change it attempted
 *   failed and has not been redone. Sent once; if the run still ends with the change outstanding,
 *   however it ends, the user is told it was not made. Null turns the check off.
 * @param bareCallTurn words the call a natively calling backend's model made, for a backend that
 *   cannot send the provider that call as it was made (its call ledger misses), so the model would
 *   not otherwise see it made the call; one whose ledger hits replaces this turn. Receives
 *   the calls the run makes, the terminal tool's left out. A reply that wrote nothing is stored as
 *   this text; one with prose, as the prose, a blank line, then this text. Either is stored only
 *   when the batch runs (or is shown a repeat's prompt), never for a run ended before it. A reply
 *   whose calls are in its own text, as a text-mode backend's are, keeps that text as its turn.
 *   Null stores only the prose, and nothing for a reply without any.
 */
class AgentLoop(
    private val formatToolResults: ToolResultsFormatter,
    private val maxIterations: Int = DEFAULT_MAX_ITERATIONS,
    private val maxConsecutiveRepeats: Int = DEFAULT_MAX_CONSECUTIVE_REPEATS,
    private val maxTurnsWithoutProgress: Int = DEFAULT_MAX_TURNS_WITHOUT_PROGRESS,
    private val extractToolCalls: (String) -> List<ToolCall> = ToolCallExtractor::extractToolCalls,
    private val diagnoseUnparsedReply: (String) -> ToolCallExtractor.UnparsedReply? =
        ToolCallExtractor::diagnoseUnparsedReply,
    private val terminalTool: String? = null,
    private val unfinishedTurn: (suspend () -> String)? = null,
    private val repeatedAfterSuccessTurn: (suspend () -> String)? = null,
    private val requiredToolTurn: (suspend (String) -> String)? = null,
    private val unappliedWriteTurn: (suspend () -> String)? = null,
    private val bareCallTurn: (suspend (List<ToolCall>) -> String)? = null,
    private val notRunResult: suspend (String) -> String = { "Not run." },
) {

    companion object {
        /**
         * Max model turns per user message, as a backstop against a model that never stops calling
         * tools. At 8 a two-line rename ran out mid-way and left the file half-edited; the
         * repeated-call guard and per-write approval are the tighter limits.
         */
        const val DEFAULT_MAX_ITERATIONS = 16

        /**
         * Consecutive identical tool-call batches tolerated before aborting as
         * [StopReason.REPEATED]; a truncated result can make one repeat legitimate.
         */
        const val DEFAULT_MAX_CONSECUTIVE_REPEATS = 2

        /**
         * Turns that may introduce no tool-call signature the run has not already used, before
         * aborting as [StopReason.CYCLING]. Rotating between a handful of reads is the shape this
         * catches; [DEFAULT_MAX_CONSECUTIVE_REPEATS] only ever compares a turn against the one
         * before it, so a rotation runs the step budget out instead.
         */
        const val DEFAULT_MAX_TURNS_WITHOUT_PROGRESS = 3

        /** The key [UnappliedWrites] keeps for a failed write whose call named no file. */
        private const val UNNAMED = ""
    }

    /**
     * One model turn, as the loop reads it and as the transcript keeps it.
     *
     * The two differ for a natively-calling backend: [text] carries the provider's calls rendered
     * as `<tool_call>` envelopes so extraction reads them by the one path a text-mode call takes,
     * while [historyText] is what the model actually wrote. Storing the envelopes would show the
     * model its own calls in a format the system prompt says is not read, which invites it to write
     * the next one as text.
     *
     * @property text the reply tool extraction reads.
     * @property historyText the ASSISTANT turn to store; the same text unless the caller says
     *   otherwise. A native terminal call that ends the run adds its answer after it.
     * @property nativeCalls the calls the backend reported natively, in its order; their ids carry
     *   each result back as a [ChatMessage.toolResult], so the backend can send the provider a real
     *   call and result pair.
     */
    data class ModelReply(
        val text: String,
        val historyText: String = text,
        val nativeCalls: List<LlmInferenceService.ToolCallRequest> = emptyList(),
    )

    /** Callbacks so the caller can drive UI/state; all no-ops by default. */
    interface Events {
        /**
         * A model turn is about to be generated. Each turn is one step of the run's limit.
         * @param turn 1-based turn index.
         * @param maxTurns the turn the run stops at with tools still outstanding.
         */
        suspend fun onTurnStarted(turn: Int, maxTurns: Int) {}

        /**
         * A model turn finished.
         * @param turn 1-based turn index.
         * @param text the model's reply, already streamed into the UI.
         */
        suspend fun onModelTurn(turn: Int, text: String) {}

        /**
         * A tool batch was executed; the caller renders it.
         * @param turn 1-based turn index.
         * @param calls the tool calls that ran.
         * @param results their results, positionally aligned with [calls].
         */
        suspend fun onToolResults(turn: Int, calls: List<ToolCall>, results: List<ToolResult>) {}

        /**
         * The loop stopped after hitting the iteration cap while still calling tools.
         * @param turns total turns run.
         */
        suspend fun onMaxIterationsReached(turns: Int) {}

        /**
         * The loop stopped after the model repeated identical tool calls.
         * @param turns total turns run.
         */
        suspend fun onRepeatedToolCalls(turns: Int) {}

        /**
         * The loop stopped because several turns in a row introduced no action the run had not
         * already taken — a rotation the consecutive-repeat guard cannot see.
         * @param turns total turns run.
         * @param staleLimit the configured no-progress limit the run hit; the same number every
         *   time, since the guard stops the moment the count reaches it.
         */
        suspend fun onNoProgressCycle(turns: Int, staleLimit: Int) {}

        /**
         * The model re-issued the batch it had just run successfully a second time in a run (or the
         * loop has no turn to ask it to answer), so the run ends without the terminal tool.
         *
         * Fires instead of [onFinalAnswer]; the model said nothing, so the reporter must tell the
         * user why the run stopped.
         *
         * @param turn 1-based turn index.
         */
        suspend fun onRepeatAfterSuccess(turn: Int) {}

        /**
         * The model re-issued the batch it had just run successfully. The batch is not run again;
         * the run is given one more turn, told its earlier result is above and to answer the user.
         *
         * @param turn 1-based turn index.
         * @param lastAsk whether repeating the batch again ends the run without an answer.
         */
        suspend fun onRepeatAfterSuccessRetry(turn: Int, lastAsk: Boolean) {}

        /**
         * The model called the terminal tool to finish.
         * @param turn 1-based turn index.
         * @param message the model's final answer.
         */
        suspend fun onFinalAnswer(turn: Int, message: String) {}

        /**
         * The reply read like a tool call but none could be parsed out of it, so nothing ran.
         * @param turn 1-based turn index.
         * @param reason why the call could not be read.
         */
        suspend fun onUnparsedReply(turn: Int, reason: ToolCallExtractor.UnparsedReply) {}

        /**
         * The model stopped calling tools with the last batch's failure unaddressed.
         *
         * Distinct from [onFinalAnswer]: the task did not finish, so a run that ends here must not
         * be reported as completed.
         *
         * @param turn 1-based turn index.
         */
        suspend fun onAbandonedAfterFailure(turn: Int) {}

        /**
         * A run that has used tools replied without the terminal tool, so it was asked to finish
         * or carry on rather than being ended on that reply.
         *
         * @param turn 1-based turn index.
         */
        suspend fun onUnfinishedReply(turn: Int) {}

        /**
         * The run was told to call [tool] before answering and tried to finish without it, so it
         * was asked to call it; a backend that forces the call never reaches this.
         *
         * @param turn 1-based turn index.
         * @param tool the tool the run had to call.
         */
        suspend fun onRequiredToolSkipped(turn: Int, tool: String) {}

        /**
         * The run tried to finish, by answering or by repeating a look it had just taken, while a
         * file change it attempted had failed and had not been redone, so it was told the change
         * was not made rather than being ended on a reply that probably says it was.
         *
         * @param turn 1-based turn index.
         */
        suspend fun onUnappliedWriteAnswer(turn: Int) {}

        /**
         * The run ended with a failed file change still outstanding, so whatever the last reply
         * says, the change was not made. Fires after the event for how the run ended, if it has one.
         *
         * @param turn 1-based turn index.
         */
        suspend fun onChangeNotMade(turn: Int) {}
    }

    /** Why the loop stopped. */
    enum class StopReason {
        /** The model ended the run itself, with nothing outstanding. */
        COMPLETED,

        /** The step budget ran out first. */
        MAX_ITERATIONS,

        /** The model kept re-issuing a batch that was not working. */
        REPEATED,

        /** The model kept re-using actions it had already taken, without introducing a new one. */
        CYCLING,

        /** A reply meant to call a tool and no call could be read out of it. */
        UNPARSABLE,

        /** The model gave up: it stopped calling tools with a failed one unaddressed. */
        ABANDONED,
    }

    /**
     * Outcome of a run; [completed] is true when the model ended on its own with nothing left
     * outstanding, which is not the same as the loop simply having stopped.
     * @property turns model turns executed.
     * @property reason why the loop stopped.
     * @property answerTurn the ASSISTANT turn a native terminal call's answer left last in the history: its
     *   prose, then the answer. Null when the run stored none: a text-mode reply, whose turn already holds
     *   the answer; a blank answer; or an answer the run refused, as an ABANDONED stop does, so a false
     *   "done" is not kept. The one record of that turn, for a caller that saves the transcript elsewhere.
     */
    data class Result(val turns: Int, val reason: StopReason, val answerTurn: String? = null) {
        val completed: Boolean get() = reason == StopReason.COMPLETED
    }

    /**
     * Runs the tool loop until the model stops calling tools or a limit is hit.
     * @param history transcript, mutated in place; seed it with the user message.
     * @param generate renders one model turn from the transcript so far. Receives the turns
     *   structurally rather than pre-flattened, so a backend that speaks a real chat format can
     *   emit one turn per message; flattening callers can use [renderTranscript]. Returns a
     *   [ModelReply], whose two texts a natively-calling caller sets apart.
     * @param executeTools runs a batch of tool calls.
     * @param pathsOf the project paths a call names; the progress guard counts an earlier look at
     *   one a later call rewrote as a new action again rather than as a repeat.
     * @param changesPaths whether a call rewrites what it names. One that succeeds without writing a
     *   file, such as a shell command, is taken to have touched every file.
     * @param writesFiles whether a call writes a file's content. Only these calls' failures count as a
     *   change not made, and only their successes as one redone: a shell command also changes the
     *   project, but its success says nothing about a failed edit.
     * @param writtenFilesOf the files a [writesFiles] call writes, each as one key however the call
     *   spelled its path. A key that is a bare file name, for a path that named no existing file, is
     *   also matched by a later write to any path ending in that name.
     * @param changeOf what a [writesFiles] call changes apart from its file, equal for two calls that
     *   make the same change however they spell their arguments; the call itself by default. The
     *   file is the one the tool reports in [ToolResult.file].
     * @param canonicalName the registered name a call's tool resolves to, e.g. `Run_Shell_Command` to
     *   `run_shell_command`; the name itself when none does. Everything keyed by tool name reads it.
     * @param requiredTool a tool the run must call before it may finish, e.g. a web search before a
     *   code review; asked for once through [requiredToolTurn]. Null requires nothing.
     * @param asksTwiceToAnswer whether a run that repeats its batch once more, after being asked to
     *   answer, is asked a second time before it is ended: for a caller that can then make the model
     *   answer; see [Events.onRepeatAfterSuccessRetry].
     * @param events UI/state callbacks.
     * @return the run [Result].
     */
    suspend fun run(
        history: MutableList<ChatMessage>,
        generate: suspend (turns: List<ChatMessage>) -> ModelReply,
        executeTools: suspend (List<ToolCall>) -> List<ToolResult>,
        pathsOf: (ToolCall) -> Set<String> = { emptySet() },
        changesPaths: (ToolCall) -> Boolean = { false },
        writesFiles: (ToolCall) -> Boolean = { false },
        writtenFilesOf: (ToolCall) -> Set<String> = pathsOf,
        changeOf: (ToolCall) -> Any = { it },
        canonicalName: (String) -> String = { it },
        requiredTool: String? = null,
        asksTwiceToAnswer: Boolean = false,
        events: Events = object : Events {},
    ): Result {
        var turn = 0
        val progress = ToolCallProgressGuard(
            maxConsecutiveRepeats,
            maxTurnsWithoutProgress,
            pathsOf,
            changesPaths,
        )
        // Once a tool has run, only the terminal tool finishes the run; see [unfinishedTurn].
        var toolsRan = false
        var askedToFinish = false
        var asksAfterRepeat = 0
        val maxAsksAfterRepeat = if (asksTwiceToAnswer) 2 else 1
        val unapplied = UnappliedWrites(progress)
        // Cleared once the tool runs or has been asked for, so a model that refuses it still stops.
        var requiredPending = requiredTool != null && requiredToolTurn != null
        while (turn < maxIterations) {
            turn++
            events.onTurnStarted(turn, maxIterations)

            val reply = generate(history.toList())
            val text = reply.text
            // A native call with no prose beside it leaves no text to record, and an empty turn is
            // not harmless: Gemini rejects a content part whose text is empty. bareCallTurn words a
            // turn for it below, once the calls the run makes are known.
            val proseIndex = history.size
            if (reply.historyText.isNotBlank()) {
                history.add(ChatMessage(Role.ASSISTANT, reply.historyText))
            }
            events.onModelTurn(turn, text)

            val calls = extractToolCalls(text)
            if (calls.isEmpty()) {
                // A reply with no call is an ordinary answer; one that meant to call and failed to
                // is a silent dead end, and reporting it COMPLETED is what hid it from the user.
                val unparsed = diagnoseUnparsedReply(text)
                if (unparsed != null) {
                    events.onUnparsedReply(turn, unparsed)
                    return unapplied.stop(turn, StopReason.UNPARSABLE, events)
                }
                if (requiredPending) {
                    requiredPending = false
                    askForRequiredTool(turn, requiredTool!!, history, events)
                    continue
                }
                // A prose answer can claim a failed change as readily as a terminal-tool one.
                if (unapplied.warn(turn, history, events)) continue
                // Asked once per stretch of prose, so a model that will not call it still stops. Also
                // after the warning: prose then may be the model saying how it will redo the change.
                if (toolsRan && !askedToFinish && unfinishedTurn != null) {
                    askedToFinish = true
                    events.onUnfinishedReply(turn)
                    history.add(ChatMessage(Role.USER, unfinishedTurn.invoke()))
                    continue
                }
                if (unapplied.outstanding) return unapplied.stop(turn, StopReason.ABANDONED, events)
                // Prose after a failed batch is the model giving up, not finishing: the run ends
                // with the user's request unmet, so reporting it COMPLETED overstates the outcome.
                if (progress.lastBatchFailed) {
                    events.onAbandonedAfterFailure(turn)
                    return Result(turn, StopReason.ABANDONED)
                }
                return Result(turn, StopReason.COMPLETED)
            }

            // Terminal tool alone ends the loop; if co-emitted with real tools, run those first.
            // Renamed once here: the progress guard and the result caps look tools up by exact name.
            val nativeOf = matchNative(calls, reply.nativeCalls)
            val realIndices = calls.indices.filterNot { i ->
                terminalTool != null && isTerminalToolName(calls[i].name, terminalTool)
            }
            val realCalls = realIndices.map { calls[it].copy(name = canonicalName(calls[it].name)) }
            val realNative = realIndices.map { nativeOf[it] }
            // Without the call in its own turn the model never sees it made it: a backend that cannot
            // pair the results with its saved call (a restored chat, another backend) sends them as
            // user text after its own request, and it asks for the same call again (ADFA-7340). One
            // that can replaces this turn with the call as the provider sent it. Prose beside a call does not
            // change that, so the call is worded after it. A text-mode reply's text already holds
            // its call envelopes, which is how it differs: the loop reads `text`, the turn is
            // `historyText`, and they differ only when a backend sent calls apart from its prose.
            // Stored only once the batch will run, so a run ended on the verdict leaves no call
            // turn without results behind it.
            val recordCall: suspend () -> Unit = {
                if (realCalls.isNotEmpty() && bareCallTurn != null) {
                    val prose = reply.historyText
                    if (prose.isBlank()) {
                        history.add(ChatMessage(Role.ASSISTANT, bareCallTurn.invoke(realCalls)))
                    } else if (reply.text != prose) {
                        history[proseIndex] = ChatMessage(Role.ASSISTANT, prose + "\n\n" + bareCallTurn.invoke(realCalls))
                    }
                }
            }
            // Only the terminal tool: an answer, which a run owing its required tool may not give yet.
            if (realCalls.isEmpty() && requiredPending) {
                requiredPending = false
                askForRequiredTool(turn, requiredTool!!, history, events)
                continue
            }
            val terminalIndex = terminalTool?.let { tt -> calls.indexOfFirst { isTerminalToolName(it.name, tt) } } ?: -1
            val terminal = calls.getOrNull(terminalIndex)
            // A native terminal call's answer is in its arguments, not in any turn: without it the next
            // prompt follows the last tool result, and the model does not know what it answered
            // (ADFA-7340). A text-mode reply's turn already holds the call, answer and all.
            // Returns the turn it stored, or null when it stored none; see [Result.answerTurn].
            val recordAnswer: () -> String? = recordAnswer@{
                val answer = terminal?.let { respondMessageOf(it.args) }.orEmpty()
                if (answer.isBlank() || nativeOf[terminalIndex] == null) return@recordAnswer null
                val prose = reply.historyText
                val stored = if (prose.isBlank()) answer else prose + "\n\n" + answer
                val turnMessage = ChatMessage(Role.ASSISTANT, stored)
                if (prose.isBlank()) history.add(turnMessage) else history[proseIndex] = turnMessage
                stored
            }
            if (terminal != null && realCalls.isEmpty()) {
                if (unapplied.warn(turn, history, events)) continue
                // Told once and answered again: the user's change is still not made.
                if (unapplied.outstanding) return unapplied.stop(turn, StopReason.ABANDONED, events)
                val answerTurn = recordAnswer()
                events.onFinalAnswer(turn, respondMessageOf(terminal.args).orEmpty())
                return Result(turn, StopReason.COMPLETED, answerTurn)
            }

            when (progress.inspect(realCalls)) {
                ToolCallProgressGuard.Verdict.CYCLING -> {
                    events.onNoProgressCycle(turn, progress.staleTurns)
                    return unapplied.stop(turn, StopReason.CYCLING, events)
                }
                ToolCallProgressGuard.Verdict.ASSUME_COMPLETE -> {
                    // An answer sent with the repeat owes the required tool as much as a plain one.
                    if (terminal != null && requiredPending) {
                        requiredPending = false
                        askForRequiredTool(turn, requiredTool!!, history, events)
                        continue
                    }
                    // A repeated look is not completion while the change the user asked for failed.
                    if (unapplied.warn(turn, history, events)) continue
                    if (unapplied.outstanding) return unapplied.stop(turn, StopReason.ABANDONED, events)
                    // The turn that repeats also answered: that is the answer, so nothing is asked.
                    if (terminal != null) {
                        val answerTurn = recordAnswer()
                        events.onFinalAnswer(turn, respondMessageOf(terminal.args).orEmpty())
                        return Result(turn, StopReason.COMPLETED, answerTurn)
                    }
                    // A read-only question not yet answered looks the same as a finished write, so the
                    // run gets a turn to answer before it is ended; the repeated batch is not run.
                    if (asksAfterRepeat < maxAsksAfterRepeat && repeatedAfterSuccessTurn != null) {
                        asksAfterRepeat++
                        // The answer may be prose, which then ends the run without another prompt.
                        askedToFinish = true
                        events.onRepeatAfterSuccessRetry(turn, lastAsk = asksAfterRepeat == maxAsksAfterRepeat)
                        // The call turn first: the prompt below answers the call it shows.
                        recordCall()
                        val prompt = repeatedAfterSuccessTurn.invoke()
                        // Every native call needs a result; the prompt is each one's, as none ran.
                        if (reply.nativeCalls.isEmpty()) {
                            history.add(ChatMessage(Role.USER, prompt))
                        } else {
                            reply.nativeCalls.forEach { history.add(ChatMessage.toolResult(it.callId, it.name, prompt)) }
                        }
                        continue
                    }
                    events.onRepeatAfterSuccess(turn)
                    return Result(turn, StopReason.COMPLETED)
                }
                ToolCallProgressGuard.Verdict.REPEATED -> {
                    events.onRepeatedToolCalls(turn)
                    return unapplied.stop(turn, StopReason.REPEATED, events)
                }
                ToolCallProgressGuard.Verdict.PROCEED -> Unit
            }

            recordCall()
            val results = executeTools(realCalls)
            if (realCalls.any { it.name == requiredTool }) requiredPending = false
            toolsRan = true
            askedToFinish = false
            // The extra turn invited a different call: once one has worked, a later repeat has the
            // run's progress behind it again and is asked too. Alternating between calls cannot make
            // this loop for ever, as the progress guard ends a run that keeps reissuing known batches.
            if (results.isNotEmpty() && results.all { it.success }) asksAfterRepeat = 0
            progress.recordResults(results)
            unapplied.record(realCalls.zip(results), writesFiles, changesPaths, writtenFilesOf, changeOf)
            events.onToolResults(turn, realCalls, results)
            history.addAll(resultTurns(realNative, formatToolResults.format(realCalls, results), reply.nativeCalls))
        }

        events.onMaxIterationsReached(turn)
        return unapplied.stop(turn, StopReason.MAX_ITERATIONS, events)
    }

    /**
     * The file changes a run attempted that failed and have not been redone, keyed by file so a
     * success on one file does not hide a failure on another, and what an answer or an ending does
     * while one is outstanding. Inert when [unappliedWriteTurn] is null.
     *
     * @param progress the run's guard, told when the run is sent back to look at the file again.
     */
    private inner class UnappliedWrites(private val progress: ToolCallProgressGuard) {
        private val failed = mutableSetOf<String>()
        // Each change that has worked this run, with its file, and the write count it left the file at.
        private val applied = mutableMapOf<Pair<Any, String>, Int>()
        // Successful writes and project changes so far, the last to each file, and the last to any file.
        private var writes = 0
        private val lastWriteTo = mutableMapOf<String, Int>()
        private var lastWriteAnywhere = 0
        private var warned = false

        /** Whether a failed change is outstanding, with the check on. */
        val outstanding: Boolean get() = unappliedWriteTurn != null && failed.isNotEmpty()

        /**
         * Records one batch: its file writes, and the calls that changed the project otherwise.
         *
         * A success, or a call the user refused or corrected at the approval dialog, settles
         * failures on its file from earlier batches only: the model wrote the batch before it saw
         * any of its results, so a success beside a failure on the same file is another change, not
         * the failed one redone. A later success on that file is taken for the redo. Which change a
         * retry redoes cannot be read off its text, and taking it for another change would report a
         * change that was made as not made. A call that names no file cannot be matched, so any
         * later success settles it.
         *
         * A failure is not counted when it repeats a change that worked this run, the same change
         * to the same file as the tool resolved it ([ToolResult.file]), and failed as that repeat
         * does once the change is made: [ToolResult.alreadyMade] whatever came between, or
         * [ToolResult.madeIfUnchanged] when nothing has written the file since the change worked.
         * Nothing is read off the file's text: after another write to it, a rewrite from a stale read
         * may have put the old text back in a form the repeat cannot find, or the model may have
         * changed the text again, and the two look alike. Such a repeat counts, and the run is sent to
         * look. A write that names no file, and any other call that changes the project, count as a
         * write to every file: a shell command or an MCP tool may write any, so even one that only
         * read (`cat`) makes a later made repeat count. A create's repeat is taken for made whatever
         * came between: the file it made is still there, though what it holds may have changed.
         *
         * @param batch the batch's calls with their results, in the order they ran.
         * @param writesFiles whether a call writes a file.
         * @param changesProject whether a call changes the project.
         * @param filesOf the keys of the files a call writes.
         * @param changeOf what a call changes apart from its file, compared to tell a repeat from
         *   another change.
         */
        fun record(
            batch: List<Pair<ToolCall, ToolResult>>,
            writesFiles: (ToolCall) -> Boolean,
            changesProject: (ToolCall) -> Boolean,
            filesOf: (ToolCall) -> Set<String>,
            changeOf: (ToolCall) -> Any,
        ) {
            if (unappliedWriteTurn == null) return
            val writes = batch.filter { (call, _) -> writesFiles(call) }
            // Keys are looked up only while something is outstanding: an edit's can walk the project.
            if (failed.isNotEmpty()) {
                for ((call, result) in writes) {
                    if (!result.success && !result.notApproved) continue
                    val files = filesOf(call)
                    // A resolved key also settles a failure keyed by the file's bare name. A key with
                    // none (`app/`) must not settle the failure of a call that names no file.
                    files.forEach { file ->
                        failed.remove(file)
                        file.substringAfterLast('/').takeIf { it.isNotEmpty() }?.let(failed::remove)
                    }
                    if (files.isEmpty() || result.success) failed.remove(UNNAMED)
                }
            }
            for ((call, result) in batch) {
                val write = writesFiles(call)
                val file = result.file
                if (result.success) {
                    if (write && file != null) {
                        lastWriteTo[file] = ++this.writes
                        applied[changeOf(call) to file] = this.writes
                    } else if (write || changesProject(call)) {
                        lastWriteAnywhere = ++this.writes
                    }
                    continue
                }
                if (!write || result.notApproved || isMadeRepeat(call, result, changeOf)) continue
                failed.addAll(filesOf(call).ifEmpty { setOf(UNNAMED) })
            }
            // Re-armed once nothing is outstanding, so a later failure gets its own warning.
            if (failed.isEmpty()) warned = false
        }

        /** Whether a failed [call] repeats a change that worked and failed only because it is made. */
        private fun isMadeRepeat(call: ToolCall, result: ToolResult, changeOf: (ToolCall) -> Any): Boolean {
            val file = result.file ?: return false
            if (!result.alreadyMade && !result.madeIfUnchanged) return false
            val madeAt = applied[changeOf(call) to file] ?: return false
            return result.alreadyMade || (lastWriteTo[file] == madeAt && lastWriteAnywhere < madeAt)
        }

        /**
         * Tells a run that answers over an [outstanding] failure that the change was not made; once,
         * until it is re-armed.
         * @return true when the run was told and goes on; false when nothing is outstanding or the
         *   run was told already.
         */
        suspend fun warn(turn: Int, history: MutableList<ChatMessage>, events: Events): Boolean {
            if (!outstanding || warned) return false
            warned = true
            events.onUnappliedWriteAnswer(turn)
            history.add(ChatMessage(Role.USER, unappliedWriteTurn!!.invoke()))
            // The turn asks for a fresh read, which must not end the run as a look repeated.
            progress.allowRepeatOfLastBatch()
            return true
        }

        /** Ends the run for [reason], first telling the user when a failed change is [outstanding]. */
        suspend fun stop(turn: Int, reason: StopReason, events: Events): Result {
            if (outstanding) events.onChangeNotMade(turn)
            return Result(turn, reason)
        }
    }

    /**
     * Each extracted call's native request, matched in order by name and arguments; null for a call
     * the reply's own text carried. Compared as rendered envelopes, the form extraction read them from.
     */
    private fun matchNative(
        calls: List<ToolCall>,
        nativeCalls: List<LlmInferenceService.ToolCallRequest>,
    ): List<LlmInferenceService.ToolCallRequest?> {
        val unused = nativeCalls.toMutableList()
        return calls.map { call ->
            val key = ToolCallExtractor.renderEnvelope(call.name, call.args)
            val index = unused.indexOfFirst { ToolCallExtractor.renderEnvelope(it.name, it.args.orEmpty()) == key }
            if (index < 0) null else unused.removeAt(index)
        }
    }

    /**
     * The turns that carry a batch's results: a [ChatMessage.toolResult] for every native call, in
     * the backend's order, and one user turn for the calls that had none. A native call that did not
     * run (the terminal tool beside others, or a call extraction did not read) gets [notRunResult],
     * as a provider refuses a call left without a result.
     *
     * @param natives each executed call's native request, or null; aligned with [bodies].
     * @param bodies each executed call's result body.
     * @param nativeCalls every call the backend reported for the reply.
     */
    private suspend fun resultTurns(
        natives: List<LlmInferenceService.ToolCallRequest?>,
        bodies: List<String>,
        nativeCalls: List<LlmInferenceService.ToolCallRequest>,
    ): List<ChatMessage> {
        val byNative = HashMap<LlmInferenceService.ToolCallRequest, String>()
        val text = mutableListOf<String>()
        bodies.forEachIndexed { i, body ->
            val native = natives.getOrNull(i)
            if (native == null) text += body else byNative[native] = body
        }
        val turns = nativeCalls.mapTo(mutableListOf()) {
            ChatMessage.toolResult(it.callId, it.name, byNative[it] ?: notRunResult(it.name))
        }
        if (text.isNotEmpty()) turns += ChatMessage(Role.USER, text.joinToString("\n\n"))
        return turns
    }

    /** Records the reply as not finishing the run and asks for [tool] in the next user turn. */
    private suspend fun askForRequiredTool(
        turn: Int,
        tool: String,
        history: MutableList<ChatMessage>,
        events: Events,
    ) {
        events.onRequiredToolSkipped(turn, tool)
        history.add(ChatMessage(Role.USER, requiredToolTurn!!.invoke(tool)))
    }

    /**
     * Flattens the transcript into one prompt string, with no trailing "Assistant:" cue, which the
     * backend appends itself. Only for backends whose transport carries a single string; one that
     * renders real conversation turns must be handed the [ChatMessage] list instead.
     * @param history the conversation so far.
     * @return the rendered prompt.
     */
    fun renderTranscript(history: List<ChatMessage>): String {
        val sb = StringBuilder()
        for ((index, message) in history.withIndex()) {
            if (index > 0) sb.append("\n\n")
            when (message.role) {
                Role.ASSISTANT -> sb.append("Assistant: ").append(message.content)
                else -> sb.append(message.content)
            }
        }
        return sb.toString()
    }
}
