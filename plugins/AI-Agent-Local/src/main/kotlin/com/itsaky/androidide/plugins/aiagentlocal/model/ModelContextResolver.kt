package com.itsaky.androidide.plugins.aiagentlocal.model

/**
 * What one model load should get — context size and KV cache type — and the header behind them.
 *
 * @property contextTokens the context to load with; always a value [ContextSizePolicy] returned
 * @property kvType the type the KV cache will be stored as, which is what that context was sized
 *   against; the two are decided together or they describe different allocations
 * @property fallbackContextTokens the context the same RAM buys under [KvCacheType.F16], for the
 *   native fallback when llama.cpp refuses a quantized cache; equals [contextTokens] when [kvType]
 *   is already [KvCacheType.F16]
 * @property header the model's parsed metadata, or null when it could not be read
 */
internal data class ModelContextSize(
    val contextTokens: Int,
    val kvType: KvCacheType,
    val fallbackContextTokens: Int,
    val header: GgufHeader?,
) {

    /** The context the model claims to support, or null when the header did not say. */
    val advertisedTokens: Long? get() = header?.contextLength
}

/**
 * Decides what one model load gets on this device — context size and KV cache type — from the header
 * someone else already read. Pure, so the load path can take its free-RAM reading after an unload
 * and still price the same header the embedding-model guard used. See ADFA-5187 and ADFA-5188.
 */
internal object ModelContextResolver {

    /**
     * Fails open by construction, with no error path of its own: a null header is what
     * [GgufHeaderReader.read] returns for anything it could not open or parse, and
     * [ContextSizePolicy.choose] answers its default for one.
     *
     * @param header the model's parsed metadata, or null when it could not be read
     * @param availableBytes free RAM in bytes, or null when it could not be read
     * @param modelSizeBytes the model file's size in bytes, or null when it could not be read; the
     *   weights are charged against free RAM before the KV cache gets a budget
     * @return the context and cache type to load with, and the header behind them
     */
    fun resolve(
        header: GgufHeader?,
        availableBytes: Long?,
        modelSizeBytes: Long?,
    ): ModelContextSize {
        // A quantized cache buys about twice the context out of the same RAM, but llama.cpp reads a
        // prompt through its fast attention path only into an unquantized one. So the quantized
        // type is loaded only where it is what buys the longer context.
        val longestType = ContextSizePolicy.chooseKvCache(header)
        val contextTokens = ContextSizePolicy.choose(header, availableBytes, modelSizeBytes, longestType)
        val f16Tokens = if (longestType == KvCacheType.F16) {
            contextTokens
        } else {
            ContextSizePolicy.choose(header, availableBytes, modelSizeBytes, KvCacheType.F16)
        }
        return ModelContextSize(
            contextTokens = contextTokens,
            kvType = if (f16Tokens >= contextTokens) KvCacheType.F16 else longestType,
            fallbackContextTokens = f16Tokens,
            header = header,
        )
    }
}
