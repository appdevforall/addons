package org.appdevforall.codeonthego.plugins.aicore.tool

import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.LlmConfig

/**
 * A copy of this config with one extra parameter set, for a turn that differs from the run's others.
 *
 * @param key the parameter.
 * @param value its value.
 * @return a new config; the receiver is unchanged.
 */
fun LlmConfig.withExtraParam(key: String, value: Any): LlmConfig {
    val original = this
    return LlmConfig(original.backendId).apply {
        modelName = original.modelName
        temperature = original.temperature
        maxTokens = original.maxTokens
        stopSequences = original.stopSequences
        systemPrompt = original.systemPrompt
        extraParams = original.extraParams.orEmpty() + (key to value)
    }
}
