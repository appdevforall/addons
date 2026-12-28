package org.appdevforall.codeonthego.plugins.aiagentgemini.prompt.config

import org.appdevforall.codeonthego.plugins.ai.prompt.PromptConfigStore



/** This plugin's prompt config, filled on activation and read by every chat turn. */
val sharedPromptConfig: PromptConfigStore<GeminiPromptConfig> = PromptConfigStore(GeminiPromptConfigParser)
