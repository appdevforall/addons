package com.itsaky.androidide.plugins.aiagentlocal.backend

/** One turn of a conversation, as it is written into the prompt. */
internal data class PromptTurn(val role: String, val content: String)

/** A conversation ready to be written out: its system prompt, if any, and its turns in order. */
internal data class PromptLayout(val system: String?, val turns: List<PromptTurn>)

/**
 * Lays a conversation out so that each request's prompt begins with the previous request's prompt.
 *
 * The engine keeps what it has read and reads a new prompt only from the first place it differs.
 * The caller puts facts that change into the system prompt, at the very top: the time of day to the
 * minute, the file that is open. Each change made the engine read the whole conversation again,
 * which on a phone is most of the wait for an answer.
 *
 * So the system prompt a conversation started with stays where it is, and the lines of it that
 * changed since are handed to the model in front of the turn at which they changed. They stay there
 * for the rest of the conversation, which is what keeps every prompt an extension of the last.
 *
 * The next conversation keeps that system prompt too, and is told what changed in front of its
 * first turn: the engine has read those instructions and can keep them only if they are the same.
 */
internal class StablePromptLayout {

    private var pinnedSystem: String? = null
    private var sentTurns: List<PromptTurn> = emptyList()

    /** Turn index to the system prompt as the caller gave it at that turn, where it had changed. */
    private val changedAt = sortedMapOf<Int, String>()

    /**
     * Arranges a request's conversation, remembering it for the request that follows.
     *
     * @param system the system prompt as the caller built it for this request
     * @param turns every turn of the conversation so far, the one to answer last
     * @return what to write into the prompt
     */
    @Synchronized
    fun arrange(system: String?, turns: List<PromptTurn>): PromptLayout {
        val pinned = pinnedSystem
        if (pinned == null || system == null) return startOver(system, turns)

        // A turn that was replaced takes the change it carried with it. In another conversation
        // that is every turn.
        val shared = sentTurns.zip(turns).takeWhile { (sent, now) -> sent == now }.size
        changedAt.keys.removeAll { it >= shared }
        val told = changedAt.values.lastOrNull() ?: pinned
        if (system != told) {
            // Lines added or removed: which old line a new one stands for cannot be told.
            if (system.lines().size != pinned.lines().size) return startOver(system, turns)
            // Mostly other lines: telling the model each again would cost more than reading them.
            if (linesChanged(pinned, system).size * 2 > pinned.lines().size) return startOver(system, turns)
            changedAt[turns.lastIndex] = system
        }
        sentTurns = turns

        var before: String = pinned
        val updates = changedAt.mapValues { (_, now) -> linesChanged(before, now).also { before = now } }
        return PromptLayout(
            pinned,
            turns.mapIndexed { index, turn ->
                val lines = updates[index] ?: return@mapIndexed turn
                turn.copy(content = "$UPDATE_HEADING\n${lines.joinToString("\n")}\n\n${turn.content}")
            },
        )
    }

    private fun startOver(system: String?, turns: List<PromptTurn>): PromptLayout {
        pinnedSystem = system
        sentTurns = turns
        changedAt.clear()
        return PromptLayout(system, turns)
    }

    private fun linesChanged(before: String, now: String): List<String> =
        before.lines().zip(now.lines()).filter { (old, new) -> old != new }.map { (_, new) -> new }

    companion object {

        /** Introduces, to the model, lines of the system prompt that have changed since it was read. */
        const val UPDATE_HEADING = "Updated since the instructions above (these lines replace the same lines there):"
    }
}
