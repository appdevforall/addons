package android.llama.cpp

/**
 * What writing one reply cost the engine, for telling where the time went.
 *
 * @property prefillMs time spent reading the part of the prompt the KV cache did not already hold
 * @property sampleMs time spent choosing tokens, grammar checks included
 * @property decodeMs time spent running the model while writing the reply
 * @property promptTokens the prompt's length
 * @property reusedTokens how much of the prompt the KV cache already held
 * @property generatedTokens the reply's length
 * @property decodes how many times the model ran while writing; fewer than [generatedTokens] when
 *   guesses were confirmed or the grammar forced tokens
 * @property draftedTokens tokens guessed ahead
 * @property acceptedDrafts guesses the model confirmed, each a token that needed no run of its own
 * @property grammarRejects times the model's preferred token broke the grammar and the next was tried
 * @property grammarFullMasks times the grammar had to be checked against the whole vocabulary
 * @property forcedTokens tokens the grammar left no choice about, written without asking the model
 */
data class GenerationStats(
    val prefillMs: Double,
    val sampleMs: Double,
    val decodeMs: Double,
    val promptTokens: Int,
    val reusedTokens: Int,
    val generatedTokens: Int,
    val decodes: Int,
    val draftedTokens: Int,
    val acceptedDrafts: Int,
    val grammarRejects: Int,
    val grammarFullMasks: Int,
    val forcedTokens: Int,
) {

    internal companion object {

        private const val MICROS_PER_MILLI = 1000.0

        /** Reads the values in the order the native completion_stats() writes them. */
        fun from(values: LongArray) = GenerationStats(
            prefillMs = values[0] / MICROS_PER_MILLI,
            sampleMs = values[1] / MICROS_PER_MILLI,
            decodeMs = values[2] / MICROS_PER_MILLI,
            promptTokens = values[3].toInt(),
            reusedTokens = values[4].toInt(),
            generatedTokens = values[5].toInt(),
            decodes = values[6].toInt(),
            draftedTokens = values[7].toInt(),
            acceptedDrafts = values[8].toInt(),
            grammarRejects = values[9].toInt(),
            grammarFullMasks = values[10].toInt(),
            forcedTokens = values[11].toInt(),
        )
    }
}
