package com.itsaky.androidide.plugins.aicore.viewmodel

import com.itsaky.androidide.plugins.ai.prompt.PromptTemplateEngine
import com.itsaky.androidide.plugins.aicore.prompt.PromptVariables
import com.itsaky.androidide.plugins.aicore.prompt.config.AgentPromptConfig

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
     * The evidence the review is sent: [entries] in the order the calls ran, joined by blank
     * lines. When they exceed [EVIDENCE_CHARS] the oldest whole entries are left out and a first
     * line says how many, because the draft quotes the newest calls most and a cut at the end would
     * strip exactly that. The newest entry is always kept, cut only if it alone exceeds the limit.
     *
     * @param entries what the run's tools returned, one call per entry, oldest first.
     * @return the evidence text; empty when no entry has text.
     */
    fun evidenceText(entries: List<String>): String {
        val texts = entries.map { it.trim() }.filter { it.isNotEmpty() }
        if (texts.isEmpty()) return ""
        fun size(from: Int): Int = (from until texts.size).sumOf { texts[it].length } +
            ENTRY_SEPARATOR.length * (texts.size - from - 1)
        if (size(0) <= EVIDENCE_CHARS) return texts.joinToString(ENTRY_SEPARATOR)
        var first = 0
        while (first < texts.size - 1 && markerFor(first).length + ENTRY_SEPARATOR.length + size(first) > EVIDENCE_CHARS) {
            first++
        }
        val room = EVIDENCE_CHARS - markerFor(first).length - ENTRY_SEPARATOR.length
        val kept = texts.subList(first, texts.size).toMutableList()
        if (kept.size == 1 && kept[0].length > room) kept[0] = kept[0].take(room)
        return markerFor(first) + ENTRY_SEPARATOR + kept.joinToString(ENTRY_SEPARATOR)
    }

    private fun markerFor(omitted: Int): String =
        if (omitted == 1) "[1 earlier tool output was left out to fit.]"
        else "[$omitted earlier tool outputs were left out to fit.]"

    /**
     * @param config the loaded prompt config.
     * @param request what the user asked.
     * @param evidence what the run's tools returned, one call per entry, oldest first; empty when
     *   none ran. See [evidenceText] for what is kept when it is long.
     * @param draft the answer to check.
     * @return the request's user turn, each part inserted verbatim.
     */
    fun prompt(config: AgentPromptConfig, request: String, evidence: List<String>, draft: String): String {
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
            { prompt(config, "q", listOf("evidence"), "draft") },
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
