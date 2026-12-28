package org.appdevforall.codeonthego.plugins.aiagentclaude.prompt.config

import org.appdevforall.codeonthego.plugins.ai.prompt.PromptConfigStore



/** This plugin's prompt config, filled on activation and read by every chat turn. */
val sharedPromptConfig: PromptConfigStore<ClaudePromptConfig> = PromptConfigStore(ClaudePromptConfigParser)
