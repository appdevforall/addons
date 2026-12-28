package org.appdevforall.codeonthego.plugins.aicore.viewmodel

import org.appdevforall.codeonthego.plugins.ai.prompt.PromptTemplateEngine
import org.appdevforall.codeonthego.plugins.aicore.prompt.PromptVariables
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.AgentPromptConfig

/**
 * Builds the second pass over an answer holding code, and reads what comes back. One pass writing
 * a long answer broke the rules its own prompt stated (ADFA-6223); this holds the draft to them.
 * The wording is `answer_review.yml`'s and `layout.answer_review`'s; this keeps limits and parsing.
 */
internal object AnswerReview {

    /**
     * The line a complete reply ends on. The code checks for it rather than for a finish reason,
     * which the service does not report: a reply without it was cut off, and the draft stands.
     */
    const val END_MARKER = "<<END OF ANSWER>>"

    const val TEMPERATURE = 0.2f

    /** A review not back by then is abandoned; the draft stands. */
    const val TIMEOUT_MS = 180_000L

    /**
     * Longest evidence sent, marker included; a run's web results can run past what is worth the
     * tokens. When the entries do not fit, the oldest go (see [evidenceText]).
     */
    const val EVIDENCE_CHARS = 60_000

    private const val ENTRY_SEPARATOR = "\n\n"

    /** Fence that opens a code block; a reply holding one is what gets reviewed. */
    private const val FENCE = "```"

    private val THINKING = Regex("(?s)<think>.*?</think>")

    /** @return whether [reply] holds code, which is what a review is for. */
    fun holdsCode(reply: String): Boolean = reply.contains(FENCE)

    /**
     * Whether a turn's answer is reviewed. Not when its bubble opens with the failure note
     * ([AgentReplyRenderer.addsFailureNote]): the corrected draft replaces the whole bubble, so the
     * note could be rewritten away. Prose after a failed call carries no note and is reviewed.
     * @param displayText the bubble's text.
     * @param failureNoted whether the bubble opens with the failure note.
     * @return true when the answer gets the second pass.
     */
    fun reviews(displayText: String, failureNoted: Boolean): Boolean = !failureNoted && holdsCode(displayText)

    /**
     * The reply a finished run reviews, once a turn has shown [displayText]: that turn's, when it is
     * reviewed; otherwise [current]. A failed tool call clears [current] when it fails, not here:
     * the failure flag outlives the turn after it, so a code answer written after the failure and
     * then recapped by a `respond` would be dropped too.
     * @param current the reply under review so far, or null.
     * @param turn this turn's reply.
     * @param displayText this turn's bubble text.
     * @param failureNoted whether this turn's bubble opens with the failure note.
     * @return the reply to review, or null for none.
     */
    fun <T> candidateAfter(current: T?, turn: T, displayText: String, failureNoted: Boolean): T? =
        if (reviews(displayText, failureNoted)) turn else current

    /**
     * @param config the loaded prompt config.
     * @param currentTime the device's date and time, as the prompt words it.
     * @return the request's system prompt.
     */
    fun systemPrompt(config: AgentPromptConfig, currentTime: String): String =
        PromptTemplateEngine.render(
            config.answerReview.instruction,
            mapOf(PromptVariables.CURRENT_TIME to currentTime, PromptVariables.END_MARKER to END_MARKER),
        )

    /**
     * One tool call's entry in the review's evidence.
     *
     * @property text the entry, as [AgentActivity.evidenceEntry] words it.
     * @property keep whether [evidenceText] drops it last: a web tool's output or a failure's
     *   ([AgentActivity.keepsFullOutput]), not a project tool's.
     */
    data class Evidence(val text: String, val keep: Boolean = false)

    /**
     * The evidence the review is sent: [entries] in the order the calls ran, joined by blank lines.
     * When they exceed [EVIDENCE_CHARS], whole entries are left out and a first line says how many.
     * The newest entry always stays. Of the older ones the oldest project outputs go first, so a web result
     * the draft's facts rest on outlasts the files read after it; only when none is left do the oldest
     * [Evidence.keep] entries go. The newest entry is cut, and the first line says so, only if it alone
     * exceeds the limit.
     * Evidence that fits has no marker.
     *
     * @param entries what the run's tools returned, one call per entry, oldest first.
     * @return the evidence text; empty when no entry has text.
     */
    fun evidenceText(entries: List<Evidence>): String {
        val all = entries.map { Evidence(it.text.trim(), it.keep) }.filter { it.text.isNotEmpty() }
        if (all.isEmpty()) return ""
        fun size(indices: List<Int>): Int = indices.sumOf { all[it].text.length } +
            ENTRY_SEPARATOR.length * (indices.size - 1)
        var kept = all.indices.toList()
        if (size(kept) <= EVIDENCE_CHARS) return all.joinToString(ENTRY_SEPARATOR) { it.text }
        // The newest entry is never dropped: it is the call the draft most likely quotes, whatever its kind.
        val older = all.indices.filter { it != all.lastIndex }
        val dropOrder = older.filter { !all[it].keep } + older.filter { all[it].keep }
        var dropped = 0
        while (kept.size > 1 &&
            markerFor(dropped, false).length + ENTRY_SEPARATOR.length + size(kept) > EVIDENCE_CHARS
        ) {
            kept = kept - dropOrder[dropped]
            dropped++
        }
        val texts = kept.map { all[it].text }.toMutableList()
        val needsCut = texts.size == 1 &&
            (if (dropped == 0) 0 else markerFor(dropped, false).length + ENTRY_SEPARATOR.length) +
            texts[0].length > EVIDENCE_CHARS
        if (needsCut) {
            texts[0] = texts[0].take(EVIDENCE_CHARS - markerFor(dropped, true).length - ENTRY_SEPARATOR.length)
        }
        val marker = if (dropped == 0 && !needsCut) null else markerFor(dropped, needsCut)
        return listOfNotNull(marker).plus(texts).joinToString(ENTRY_SEPARATOR)
    }

    /** The line that opens evidence that was shortened: [omitted] whole outputs left out, and the last one kept [cut]. */
    private fun markerFor(omitted: Int, cut: Boolean): String {
        val left = when (omitted) {
            0 -> null
            1 -> "1 tool output was left out"
            else -> "$omitted tool outputs were left out"
        }
        return when {
            left != null && cut -> "[$left and the one kept was cut to fit.]"
            left != null -> "[$left to fit.]"
            else -> "[The tool output was cut to fit.]"
        }
    }

    /**
     * @param config the loaded prompt config.
     * @param request what the user asked.
     * @param evidence what the run's tools returned, one call per entry, oldest first; empty when
     *   none ran. See [evidenceText] for what is kept when it is long.
     * @param draft the answer to check.
     * @return the request's user turn, each part inserted verbatim.
     */
    fun prompt(config: AgentPromptConfig, request: String, evidence: List<Evidence>, draft: String): String {
        val evidenceText = evidenceText(evidence)
        val values = mapOf(
            PromptVariables.ANSWER_REVIEW_NO_EVIDENCE to config.answerReview.noEvidence,
            PromptVariables.REQUEST to request.trim(),
            PromptVariables.EVIDENCE to evidenceText,
            PromptVariables.HAS_EVIDENCE to evidenceText.isNotEmpty(),
            PromptVariables.DRAFT to draft.trim(),
        )
        return PromptTemplateEngine.render(config.layout.answerReview, values)
    }

    /**
     * The history turn that held [draft], with the corrected answer in its place. A native reply that also made
     * calls was stored as its prose, a blank line and the call text, so that text is kept: the results that
     * follow answer it.
     *
     * @param turn an ASSISTANT turn's content.
     * @param draft what the model wrote in the draft's reply (its history text).
     * @param corrected the reviewed answer.
     * @return the content to store instead of [turn]; null when [turn] is not the draft's.
     */
    fun correctedTurn(turn: String, draft: String, corrected: String): String? = when {
        turn == draft -> corrected
        turn.startsWith(draft + ENTRY_SEPARATOR) -> corrected + turn.removePrefix(draft)
        else -> null
    }

    /**
     * Which history turn is the draft's. A later turn can start with the draft too (a silent recap that adds prose
     * after it), and the last match would pick that one, so the position the draft was recorded at wins.
     *
     * @param assistantTurns the history's contents, null where the turn is not the assistant's.
     * @param draft what the model wrote in the draft's reply (its history text).
     * @param recordedAt where the draft's turn was appended, or -1 when unknown.
     * @return the draft's index; the last matching turn when [recordedAt] no longer holds it; -1 when no turn
     * matches or the draft is blank (a blank draft has no stored turn).
     */
    fun draftTurnIndex(assistantTurns: List<String?>, draft: String, recordedAt: Int): Int {
        if (draft.isBlank()) return -1
        val at = assistantTurns.getOrNull(recordedAt)
        if (at != null && correctedTurn(at, draft, "") != null) return recordedAt
        return assistantTurns.indexOfLast { it != null && correctedTurn(it, draft, "") != null }
    }

    /**
     * The corrected answer, or null to keep the draft: when the reply was cut off before
     * [END_MARKER], came back empty, or changed nothing.
     *
     * @param raw the backend's reply text.
     * @param draft the answer that was checked.
     * @return the answer to show instead of [draft], or null.
     */
    fun corrected(raw: String, draft: String): String? {
        val text = raw.replace(THINKING, "")
        val end = text.lastIndexOf(END_MARKER)
        if (end < 0) return null
        val answer = text.substring(0, end).trim()
        if (answer.isEmpty() || answer == draft.trim()) return null
        return answer
    }

    /**
     * Renders both texts, with and without evidence, to catch a name typo.
     *
     * @param config the loaded prompt config.
     * @return one message per distinct failure; empty when every render succeeds.
     */
    fun problems(config: AgentPromptConfig): List<String> {
        val renders: List<() -> String> = listOf(
            { systemPrompt(config, "Monday, 1 January 2029, 09:00 (UTC, UTC+00:00)") },
            { prompt(config, "q", listOf(Evidence("evidence")), "draft") },
            { prompt(config, "q", emptyList(), "draft") },
        )
        return renders.mapNotNull { check ->
            try {
                check()
                null
            } catch (e: IllegalArgumentException) {
                e.message
            }
        }.distinct()
    }
}
