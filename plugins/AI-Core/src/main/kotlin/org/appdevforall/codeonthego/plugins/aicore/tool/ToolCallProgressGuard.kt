package org.appdevforall.codeonthego.plugins.aicore.tool

import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult

/**
 * Judges whether a run is still getting somewhere, from the tool-call batches it issues.
 * [AgentLoop] builds one per run and asks it about every batch before running it, so the loop
 * orchestrates turns and this decides what counts as progress.
 *
 * @param maxConsecutiveRepeats identical unsuccessful batches, or live re-reads answering alike, tolerated
 *   back to back.
 * @param maxTurnsWithoutProgress turns tolerated introducing no batch the run has not already run.
 * @param pathsOf the project paths one call names, whether it reads them or rewrites them.
 * @param changesPaths whether a call rewrites what it names, so a run is not judged on novelty
 *   for a file it has just rewritten.
 */
internal class ToolCallProgressGuard(
    private val maxConsecutiveRepeats: Int,
    private val maxTurnsWithoutProgress: Int,
    private val pathsOf: (ToolCall) -> Set<String> = { emptySet() },
    private val changesPaths: (ToolCall) -> Boolean = { false },
) {

    /** What [AgentLoop] should do with the batch just inspected. */
    enum class Verdict {
        /** Nothing seen so far rules this batch out; run it. */
        PROCEED,

        /** The batch that just succeeded was re-issued, which reads as the work being finished. */
        ASSUME_COMPLETE,

        /** The same unsuccessful batch, issued once too often. */
        REPEATED,

        /** Turn after turn with no action the run had not already taken. */
        CYCLING,
    }

    // Every signature this run has issued against the paths it named, so a rotation is visible and
    // an edit invalidates the earlier looks at that file rather than whatever mentions its name.
    private val seenSignatures = mutableMapOf<String, Set<String>>()
    private var previousSignature: String? = null
    private var consecutiveRepeats = 0
    private var turnsWithoutNewSignature = 0

    // Signatures that changed a file: they survive their own invalidation, so a model rewriting one
    // file back and forth still runs out of novelty.
    private val changingSignatures = mutableSetOf<String>()
    private var currentBatchPaths = emptySet<String>()
    // Null when a changing call names no path, so nothing narrows which reads it invalidates.
    private var currentBatchWrites: Set<String>? = emptySet()
    private var currentBatchChanges = false
    private var currentBatchIsNew = false
    private var currentBatchRereadsLive = false
    private var currentSignature = ""

    // What each live re-read last answered, so a poll whose answer moved counts as progress.
    private val liveAnswers = mutableMapOf<String, List<ToolResult>>()

    // Null until a batch has run: "no tools yet" and "the tools failed" end a run differently.
    private var previousBatchSucceeded: Boolean? = null

    /** Turns running that have introduced no batch the run had not already issued. */
    val staleTurns: Int get() = turnsWithoutNewSignature

    /** True once a batch has run and failed, which makes a prose reply an abandonment. */
    val lastBatchFailed: Boolean get() = previousBatchSucceeded == false

    /**
     * Inspects the batch a turn wants to run, before it runs.
     * @param calls the batch.
     * @return what the loop should do with it.
     */
    fun inspect(calls: List<ToolCall>): Verdict {
        val signature = signatureOf(calls)
        currentSignature = signature
        currentBatchPaths = pathsNamedBy(calls)
        val writes = calls.filter(changesPaths).map { pathsNamedBy(listOf(it)) }
        currentBatchWrites = writes.takeIf { it.none(Set<String>::isEmpty) }?.flatten()?.toSet()
        currentBatchChanges = calls.any(changesPaths)
        currentBatchRereadsLive = calls.all { it.name in LIVE_READS }
        val verdict = verdictFor(signature)
        if (verdict == Verdict.PROCEED) {
            previousSignature = signature
            if (currentBatchChanges) changingSignatures.add(signature)
        }
        return verdict
    }

    /**
     * Records how the batch just run turned out.
     * @param results the batch's results, as the loop received them.
     */
    fun recordResults(results: List<ToolResult>) {
        previousBatchSucceeded = results.isNotEmpty() && results.all { it.success }
        // Polling a build that is still printing is watching it move, not going round in circles;
        // an answer that stopped changing still counts toward both limits.
        if (previousBatchSucceeded == true && currentBatchRereadsLive &&
            liveAnswers.put(currentSignature, results) != results
        ) {
            consecutiveRepeats = 0
            turnsWithoutNewSignature = 0
        }
        // A change the run had not made before makes an earlier look at the paths it rewrote a new
        // action again, so a run that edits and then verifies is not judged as going in circles.
        // A change whose handler names no path, such as a shell command, invalidates every read: there
        // is no way to tell which ones it stood for, even beside an edit that names one.
        if (previousBatchSucceeded != true || !currentBatchIsNew || !currentBatchChanges) return
        val invalidated = seenSignatures.filter { (seen, paths) ->
            seen !in changingSignatures &&
                (currentBatchWrites?.let { writes -> paths.any { it in writes } } ?: true)
        }
        seenSignatures.keys.removeAll(invalidated.keys)
    }

    /**
     * Lets the next batch repeat the last one without it reading as the work being finished, for a
     * run just told to look again. The limits on going round in circles still count it.
     */
    fun allowRepeatOfLastBatch() {
        previousSignature = null
    }

    /**
     * The paths a batch names, blanks dropped.
     * @param calls the calls to read.
     * @return their paths, as one set.
     */
    private fun pathsNamedBy(calls: List<ToolCall>): Set<String> =
        calls.flatMapTo(mutableSetOf(), pathsOf).filterTo(mutableSetOf()) { it.isNotBlank() }

    private fun verdictFor(signature: String): Verdict {
        currentBatchIsNew = signature !in seenSignatures
        seenSignatures[signature] = currentBatchPaths
        if (currentBatchIsNew) {
            turnsWithoutNewSignature = 0
        } else {
            turnsWithoutNewSignature++
            // Ahead of the repeat checks: a run that has circled this long has not finished.
            if (turnsWithoutNewSignature >= maxTurnsWithoutProgress) return Verdict.CYCLING
        }
        if (signature != previousSignature) {
            consecutiveRepeats = 0
            return Verdict.PROCEED
        }
        if (previousBatchSucceeded == true && !currentBatchRereadsLive) return Verdict.ASSUME_COMPLETE
        consecutiveRepeats++
        return if (consecutiveRepeats >= maxConsecutiveRepeats) Verdict.REPEATED else Verdict.PROCEED
    }

    /**
     * Builds a stable, order-sensitive fingerprint of a batch, so two turns are the same action
     * exactly when they call the same tools with the same arguments.
     * @param calls the batch to fingerprint.
     * @return the fingerprint string.
     */
    private fun signatureOf(calls: List<ToolCall>): String =
        calls.joinToString("|") { call ->
            call.name + "(" + call.args.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" } + ")"
        }

    private companion object {
        /** Reads whose answer changes between calls, so re-issuing one does not mean the work is done. */
        val LIVE_READS = setOf("read_app_logs", "read_ide_logs", "read_terminal_command")
    }
}
