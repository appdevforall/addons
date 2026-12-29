package org.appdevforall.codeonthego.plugins.aicore.viewmodel

import org.appdevforall.codeonthego.plugins.aicore.tool.ToolCall
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolCallExtractor
import org.appdevforall.codeonthego.plugins.aicore.tool.isTerminalToolName
import org.appdevforall.codeonthego.plugins.aicore.tool.respondMessageOf

/**
 * Decides what a model turn looks like in the transcript. Pure and string-injected so the precedence
 * is testable: it exists to stop a finished answer becoming "(no response)" because the model filed
 * it under an odd key, or wrote it as prose beside an empty `respond` envelope.
 */
object AgentReplyRenderer {

    private val THINKING = Regex("(?s)<think>.*?(</think>|$)")

    /**
     * Whether this turn leaves no bubble behind.
     *
     * A turn that only asks for tools is work in progress, not something to read: the run reports
     * it on the single activity line ([AgentActivity]), which is replaced as each call starts, and
     * a failure still gets its own message. Before that line existed every such turn appended a
     * badge bubble and every result another, which is what buried the answer.
     *
     * A turn carrying the terminal call keeps its bubble, as the only place the answer is rendered,
     * unless it is the one-line recap the finish request asks for after a prose answer already on
     * screen; a longer reply is the real answer, and a failure's warning still shows.
     *
     * @param toolCalls the calls parsed out of this turn.
     * @param terminalTool the name of the answer-carrying pseudo-tool (`respond`).
     * @param recapsShownAnswer whether the run was asked to finish after a prose turn [showsAnswer] kept.
     * @param lastToolFailed whether this run's most recent tool call failed.
     * @return true when the turn should not reach the transcript.
     */
    fun isSilentTurn(
        toolCalls: List<ToolCall>,
        terminalTool: String,
        recapsShownAnswer: Boolean = false,
        lastToolFailed: Boolean = false,
    ): Boolean {
        if (toolCalls.isEmpty()) return false
        val answers = toolCalls.filter { isTerminalToolName(it.name, terminalTool) }
        if (answers.isEmpty()) return true
        if (!recapsShownAnswer || lastToolFailed || answers.size != toolCalls.size) return false
        return answers.all { respondMessageOf(it.args).orEmpty().trim().lines().size <= 1 }
    }

    /**
     * Whether a prose turn put an answer on screen, so a recap of it would show it twice: not only
     * thinking, and not a fallback such as [noResponseText] standing in for nothing.
     * @param displayText what [render] returned for the turn.
     * @param noResponseText the fallback [render] was given.
     * @return true when the bubble holds text the model wrote for the user.
     */
    fun showsAnswer(displayText: String, noResponseText: String): Boolean {
        val visible = displayText.replace(THINKING, "").trim()
        return visible.isNotEmpty() && visible != noResponseText
    }

    /**
     * Whether [render] opens this turn's bubble with the failure note: a `respond` answer after a
     * failed tool call. Prose is shown as written.
     * @return true when the bubble carries the note.
     */
    fun addsFailureNote(toolCalls: List<ToolCall>, terminalTool: String, lastToolFailed: Boolean): Boolean =
        lastToolFailed && toolCalls.any { isTerminalToolName(it.name, terminalTool) }

    /**
     * Renders one model turn. Only reached for a turn [isSilentTurn] kept.
     * @param rawText the model's raw reply.
     * @param toolCalls the calls parsed out of it.
     * @param terminalTool the name of the answer-carrying pseudo-tool (`respond`).
     * @param lastToolFailed whether this run's most recent tool call failed.
     * @param actionFailedText the note an answer after a failed tool is shown under, in italics.
     *   The model's answer is never replaced by it: the answer often explains the failure. Read
     *   together, the note and the failed call's details above stop an answer that claims success
     *   from being taken as success.
     * @param noResponseText last-resort text when the turn carries nothing to show.
     * @param unparsedReplyText what to show for a reply that meant to call a tool and failed to.
     * @return the text to display for this turn.
     */
    fun render(
        rawText: String,
        toolCalls: List<ToolCall>,
        terminalTool: String,
        lastToolFailed: Boolean,
        actionFailedText: String,
        noResponseText: String,
        unparsedReplyText: (ToolCallExtractor.UnparsedReply) -> String,
    ): String {
        val respondCall = toolCalls.firstOrNull { isTerminalToolName(it.name, terminalTool) }
        // The answer wherever the model put it, then the prose beside an empty envelope.
        val answer = respondCall?.let {
            respondMessageOf(it.args) ?: ToolCallExtractor.proseOutsideToolCalls(rawText)
        }
        return when {
            addsFailureNote(toolCalls, terminalTool, lastToolFailed) -> {
                val note = "*$actionFailedText*"
                answer?.let { "$note\n\n$it" } ?: note
            }
            respondCall != null -> answer ?: noResponseText
            // A call that failed to parse: say so, rather than pasting the raw envelope on screen.
            else -> ToolCallExtractor.diagnoseUnparsedReply(rawText)?.let(unparsedReplyText)
                ?: rawText.ifBlank { noResponseText }
        }
    }
}
