package org.appdevforall.codeonthego.plugins.aicore.tool

/**
 * The GBNF handed to the local backend, forcing one well-formed `<tool_call>`.
 *
 * Kept beside the tool set it is derived from: the `tool` alternatives are the registered tool
 * names, so a grammar built from a stale tool list silently forbids every tool the model was just
 * told about.
 */
object ToolCallGrammar {

    /** What every built-in argument name matches; other names have to be spelled out in the grammar. */
    private val PLAIN_KEY = Regex("[a-z_]+")

    /** A name that can go between quotes in the grammar as it is; provider text, so an allowlist. */
    private val SAFE_KEY = Regex("[A-Za-z0-9_.$-]{1,64}")

    /**
     * Builds the grammar for a tool set.
     *
     * Control characters are excluded from string values so `org.json` accepts what comes back.
     * Argument keys are `[a-z_]+`, the shape every built-in uses, plus each name in [argumentNames]
     * that shape cannot spell: an MCP tool's `repoName` was in the prompt but forbidden here. Listed
     * whole, rather than by widening the character class, so built-in keys stay as constrained as
     * they were.
     *
     * @param toolNames every tool the model may call, including the terminal one.
     * @param argumentNames the argument names of those tools; ones the plain shape covers are
     *   ignored, and so is one with characters that could not be quoted safely.
     * @return the GBNF grammar string.
     */
    fun build(toolNames: List<String>, argumentNames: Collection<String> = emptyList()): String {
        val toolAlternatives = toolNames.distinct().joinToString(" | ") { "\"~$it~\"" }
        val spelledOutKeys = argumentNames.distinct()
            .filter { !PLAIN_KEY.matches(it) && SAFE_KEY.matches(it) }
            .joinToString("") { " | \"$it\"" }
        return """
            root ::= "<tool_call>{~tool~:" tool ",~args~:" args "}</tool_call>"
            tool ::= $toolAlternatives
            args ::= "{}" | "{" pair ("," pair)* "}"
            pair ::= "~" key "~:~" val "~"
            key  ::= [a-z_]+$spelledOutKeys
            val  ::= char*
            char ::= [^~\\\x00-\x1F] | "\\" [~\\/bfnrt]
        """.trimIndent().replace("~", "\\\"")
    }
}
