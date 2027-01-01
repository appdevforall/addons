package org.appdevforall.codeonthego.plugins.aicore.viewmodel

import org.appdevforall.codeonthego.plugins.aicore.logging.AgentTrace
import org.appdevforall.codeonthego.plugins.aicore.models.RunStep
import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult
import org.appdevforall.codeonthego.plugins.aicore.tool.AgentLoop
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolCall
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolCallExtractor

/**
 * Traces a run turn by turn and, for the stops a user can act on, asks [notices] to say so.
 * Split out of the chat because narrating a run is not the chat's job: the trace vocabulary is one
 * thing to read here, and the wording of a stop stays with the screen that shows it.
 *
 * @param notices where a user-visible stop is announced.
 * @param onAskedToFinish called when a prose answer is followed by a request to finish the run.
 * @param onStepStarted called as each step of the run's limit starts, before its reply.
 * @param onAskedToAnswer called when a repeated step is followed by a request to answer; told whether
 *   another repeat ends the run.
 */
internal class AgentRunReporter(
    private val notices: Notices,
    private val onAskedToFinish: () -> Unit = {},
    private val onStepStarted: (RunStep) -> Unit = {},
    private val onAskedToAnswer: (lastAsk: Boolean) -> Unit = {},
) : AgentLoop.Events {

    /**
     * The stops worth telling the user about, and nothing else the chat can do. The reporter
     * decides *that* the user is told; the implementation decides how it is worded and shown.
     */
    interface Notices {

        /**
         * The run used its whole step budget with tools still outstanding.
         * @param turns turns run.
         */
        suspend fun stepBudgetExhausted(turns: Int)

        /** The model kept re-issuing one batch that was not working. */
        suspend fun repeatedCalls()

        /** The run ended with a failed file change never redone, whatever the last reply says. */
        suspend fun changeNotMade()

        /** The model kept circling actions it had already taken. */
        suspend fun noProgress()

        /**
         * The run ended because the model repeated a step that had worked. Any reply it streamed
         * on the way stays on screen, so this does not mean the Agent gave no answer.
         */
        suspend fun repeatedStep()
    }

    override suspend fun onTurnStarted(turn: Int, maxTurns: Int) {
        onStepStarted(RunStep(turn, maxTurns))
    }

    // Numbers the turn between its reply and the tools it runs, so the step budget a run spent on
    // one tool is counted off the trace, not guessed.
    override suspend fun onModelTurn(turn: Int, text: String) {
        AgentTrace.stage("TURN", "turn=$turn chars=${text.length}")
    }

    override suspend fun onToolResults(
        turn: Int,
        calls: List<ToolCall>,
        results: List<ToolResult>,
    ) {
        calls.forEachIndexed { index, call ->
            val result = results.getOrNull(index)
            AgentTrace.stage(
                "RESULT",
                "turn=$turn ${call.name} success=${result?.success}",
                AgentTrace.preview(result?.message),
            )
        }
    }

    override suspend fun onFinalAnswer(turn: Int, message: String) {
        AgentTrace.stage(
            "ANSWER",
            "turn=$turn chars=${message.length}",
            AgentTrace.preview(message),
        )
    }

    override suspend fun onRepeatAfterSuccess(turn: Int) {
        AgentTrace.stage("LOOP", "turn=$turn assumed-complete=repeat-after-success")
        notices.repeatedStep()
    }

    override suspend fun onRepeatAfterSuccessRetry(turn: Int, lastAsk: Boolean) {
        AgentTrace.stage("LOOP", "turn=$turn asked-to-answer=repeat-after-success last=$lastAsk")
        onAskedToAnswer(lastAsk)
    }

    // No notice: AgentReplyRenderer already puts this same advice in the turn's own bubble.
    override suspend fun onUnparsedReply(turn: Int, reason: ToolCallExtractor.UnparsedReply) {
        AgentTrace.refusal("PARSE", "turn=$turn reason=$reason", "reply carried no readable tool call")
    }

    // No notice: the reply itself already carries the model's account of the failure.
    override suspend fun onAbandonedAfterFailure(turn: Int) {
        AgentTrace.refusal("LOOP", "turn=$turn", "stopped with a failed tool unaddressed")
    }

    override suspend fun onUnfinishedReply(turn: Int) {
        AgentTrace.stage("LOOP", "turn=$turn asked-to-finish=no-terminal-tool")
        onAskedToFinish()
    }

    override suspend fun onUnappliedWriteAnswer(turn: Int) {
        AgentTrace.refusal(
            "LOOP",
            "turn=$turn",
            "tried to finish with a failed file change outstanding; told it was not made",
        )
    }

    override suspend fun onChangeNotMade(turn: Int) {
        AgentTrace.refusal("LOOP", "turn=$turn", "ended with a failed file change never redone")
        notices.changeNotMade()
    }

    // Reaching this means the backend did not force the call; see VerificationPolicy.
    override suspend fun onRequiredToolSkipped(turn: Int, tool: String) {
        AgentTrace.stage("VERIFY", "turn=$turn asked-for=$tool (answered without it)")
    }

    override suspend fun onMaxIterationsReached(turns: Int) {
        AgentTrace.refusal("LOOP", "turns=$turns", "iteration cap reached")
        notices.stepBudgetExhausted(turns)
    }

    override suspend fun onRepeatedToolCalls(turns: Int) {
        AgentTrace.refusal("LOOP", "turns=$turns", "identical tool calls repeated")
        notices.repeatedCalls()
    }

    override suspend fun onNoProgressCycle(turns: Int, staleLimit: Int) {
        AgentTrace.refusal(
            "LOOP",
            "turns=$turns",
            "no new tool action for the configured $staleLimit turns",
        )
        notices.noProgress()
    }
}
