package com.itsaky.androidide.plugins.aicore.tool

/**
 * The GBNF handed to the local backend, forcing one well-formed `<tool_call>`.
 *
 * Kept beside the tool set it is derived from: the alternatives are the registered tools, so a
 * grammar built from a stale tool list silently forbids every tool the model was just told about.
 */
object ToolCallGrammar {

    /**
     * Builds the grammar for a tool set.
     *
     * A tool whose schema is an object of plain values gets its own argument rule: every required
     * argument, by name and in schema order, then any optional ones, in order. A small model
     * otherwise borrows another tool's argument names or leaves a required one out, and gets back
     * an error it does not act on. Any other tool takes any arguments.
     *
     * Control characters are excluded from string values so `org.json` accepts what comes back.
     *
     * @param tools every tool the model may call, including the terminal one, each with its
     *   JSON-schema parameters; null when unknown.
     * @return the GBNF grammar string.
     */
    fun build(tools: Map<String, Map<String, Any>?>): String {
        val names = tools.keys.toList()
        val calls = names.mapIndexed { i, name -> "t$i ::= \"~$name~,~args~:\" ${argumentsOf(tools[name])}" }
        val root = "root ::= \"<tool_call>{~tool~:\" (${names.indices.joinToString(" | ") { "t$it" }}) \"}</tool_call>\""
        return (listOf(root) + calls + SHARED_RULES).joinToString("\n").replace("~", "\\\"")
    }

    /** The rule for one tool's `args` object; the any-arguments rule when the schema is not flat. */
    private fun argumentsOf(schema: Map<String, Any>?): String {
        val properties = schema?.get("properties") as? Map<*, *> ?: return ANY_ARGUMENTS
        val pairs = properties.map { (name, property) ->
            val value = valueRuleOf((property as? Map<*, *>)?.get("type")) ?: return ANY_ARGUMENTS
            name.toString() to "\"~$name~:~\" $value \"~\""
        }
        val required = (schema["required"] as? List<*>).orEmpty().map { it.toString() }
        val (must, may) = pairs.partition { it.first in required }
        fun optionalFrom(index: Int) = may.drop(index).joinToString("") { " (\",\" ${it.second})?" }
        return when {
            must.isNotEmpty() -> "\"{\" ${must.joinToString(" \",\" ") { it.second }}${optionalFrom(0)} \"}\""
            may.isEmpty() -> "\"{}\""
            else -> "\"{\" (${may.indices.joinToString(" | ") { may[it].second + optionalFrom(it + 1) }})? \"}\""
        }
    }

    /** The value rule for a JSON-schema type; null for a list or an object. Values are all quoted. */
    private fun valueRuleOf(type: Any?): String? = when (type) {
        "boolean" -> "bool"
        "integer" -> "int"
        "array", "object" -> null
        else -> "val"
    }

    private const val ANY_ARGUMENTS = "args"

    private val SHARED_RULES = listOf(
        "args ::= \"{}\" | \"{\" pair (\",\" pair)* \"}\"",
        "pair ::= \"~\" key \"~:~\" val \"~\"",
        "key  ::= [a-z_]+",
        "val  ::= char*",
        "char ::= [^~\\\\\\x00-\\x1F] | \"\\\\\" [~\\\\/bfnrt]",
        "bool ::= \"true\" | \"false\"",
        "int  ::= [0-9]+",
    )
}
