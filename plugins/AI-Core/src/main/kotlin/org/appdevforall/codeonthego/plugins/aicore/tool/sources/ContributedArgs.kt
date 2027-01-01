package org.appdevforall.codeonthego.plugins.aicore.tool.sources

/**
 * Gives a contributed tool's arguments the types its schema asks for.
 *
 * The on-device model's grammar can only write string values, so a number reaches here as `"5"`. The
 * built-in handlers read either form, but a remote server that validates its schema refuses the
 * string.
 */
object ContributedArgs {

    /**
     * Converts each string whose schema type is an integer, number or boolean, when it reads exactly
     * as one. Everything else is left alone: the server's own error about a bad value tells the model
     * more than a guess would. So is an argument that may also be a string.
     *
     * @param schema the tool's JSON Schema, as its provider supplied it.
     * @param args the call's arguments.
     * @return the arguments to send.
     */
    fun typed(schema: Map<String, Any>, args: Map<String, Any?>): Map<String, Any?> {
        val properties = schema["properties"] as? Map<*, *> ?: return args
        return args.mapValues { (name, value) ->
            if (value is String) convert(value, typesOf(properties[name])) ?: value else value
        }
    }

    /**
     * `type` is one name or a list of them, e.g. `["integer", "null"]`. Without one, the types of the
     * `anyOf` or `oneOf` choices, which is how Python servers declare an optional number; empty when
     * any choice does not say its type, since that one may be a string.
     */
    private fun typesOf(property: Any?): Set<String> {
        val schema = property as? Map<*, *> ?: return emptySet()
        return when (val type = schema["type"]) {
            is String -> setOf(type)
            is Collection<*> -> type.filterIsInstance<String>().toSet()
            else -> {
                val choices = (schema["anyOf"] ?: schema["oneOf"]) as? Collection<*> ?: return emptySet()
                val types = choices.map { typesOf(it) }
                if (types.any { it.isEmpty() }) emptySet() else types.flatten().toSet()
            }
        }
    }

    private fun convert(raw: String, types: Set<String>): Any? {
        if ("string" in types) return null
        val text = raw.trim()
        return when {
            "boolean" in types && text.lowercase() in BOOLEANS -> text.lowercase().toBoolean()
            "integer" in types || "number" in types ->
                text.toLongOrNull()
                    ?: text.takeIf { "number" in types && DECIMAL.matches(it) }?.toDouble()?.takeIf(Double::isFinite)
            else -> null
        }
    }

    private val BOOLEANS = setOf("true", "false")

    // Not toDoubleOrNull alone, which also accepts "5f", "NaN" and hex.
    private val DECIMAL = Regex("-?[0-9]+(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
}
