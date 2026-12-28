package org.appdevforall.codeonthego.plugins.aiagentgemini.backend

import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.LlmConfig
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ToolCallRequest
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ToolCallingBackend.EXTRA_PARAM_REQUIRED_TOOL
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ToolDefinition
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Gemini's half of the native function-calling protocol: tool schemas out, `functionCall` parts in.
 *
 * Pure and free of Android types, so the shapes that decide whether a tool call runs at all are
 * unit-testable without a device or a network — see [GeminiSystemPrompt] for the same reasoning.
 */
internal object GeminiToolProtocol {

    /** Gemini's `Type` for an object, which its enum spells in upper case. */
    private const val TYPE_OBJECT = "OBJECT"

    /** Gemini's `Type` for a string, the only shape a free-form object can be declared as. */
    private const val TYPE_STRING = "STRING"

    /** Appended when an object argument has to be declared as JSON text; see [declarable]. */
    private const val AS_JSON_TEXT = " Written as a JSON object."

    /**
     * The `toolConfig` that makes the model call [config]'s required tool this turn.
     *
     * @param config the turn's config; its `required_tool` extra names the tool.
     * @param tools the tools the request declares.
     * @return the config, or null when none is required or the required one is not declared, which
     *   Gemini would refuse the whole request over.
     */
    fun requiredToolConfig(config: LlmConfig, tools: List<ToolDefinition>): JSONObject? {
        val name = config.extraParams?.get(EXTRA_PARAM_REQUIRED_TOOL) as? String ?: return null
        if (tools.none { it.name == name }) return null
        val calling = JSONObject()
            .put("mode", "ANY")
            .put("allowedFunctionNames", JSONArray().put(name))
        return JSONObject().put("functionCallingConfig", calling)
    }

    /**
     * One parsed stream chunk.
     *
     * @property text the chunk's text parts, concatenated.
     * @property calls the chunk's `functionCall` parts.
     * @property finishReason why generation stopped, on the chunk that carries it.
     * @property parts the chunk's parts as received, `thoughtSignature` included, to send the turn
     *   back with its calls' results.
     */
    data class StreamChunk(
        val text: String,
        val calls: List<ToolCallRequest>,
        val finishReason: String?,
        val parts: List<JSONObject> = emptyList(),
    ) {
        companion object {
            /** A chunk carrying nothing, for a payload that would not parse. */
            val EMPTY = StreamChunk("", emptyList(), null)
        }
    }

    /**
     * Splits the first candidate of [response] into text, tool calls, and a finish reason.
     *
     * @param response a generateContent response (or a single stream chunk)
     * @return what the chunk carried; [StreamChunk.EMPTY] when it has no candidate
     */
    fun parseChunk(response: JSONObject): StreamChunk {
        val candidates = response.optJSONArray("candidates") ?: return StreamChunk.EMPTY
        if (candidates.length() == 0) return StreamChunk.EMPTY
        val candidate = candidates.getJSONObject(0)
        val finishReason = candidate.optString("finishReason").takeIf { it.isNotEmpty() }
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
            ?: return StreamChunk("", emptyList(), finishReason)

        val text = StringBuilder()
        val calls = mutableListOf<ToolCallRequest>()
        val kept = mutableListOf<JSONObject>()
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            kept += part
            val functionCall = part.optJSONObject("functionCall")
            if (functionCall != null) calls += toolCallOf(functionCall) else text.append(part.optString("text"))
        }
        return StreamChunk(text.toString(), calls, finishReason, kept)
    }

    /** Prefix of a stand-in call id; see [toolCallOf]. */
    private const val SYNTHETIC_PREFIX = "gemini-call-"

    private val syntheticIds = AtomicLong()

    /** Whether [id] is a stand-in [toolCallOf] made for a call Gemini sent without one. */
    fun isSynthetic(id: String): Boolean = id.startsWith(SYNTHETIC_PREFIX)

    /**
     * Reads one `functionCall` part.
     *
     * A call with no `id` of its own gets a stand-in unique in this process: the name alone made
     * two calls to one tool in a turn share an id, so their results could not be told apart. The
     * stand-in is never sent: Gemini pairs such a response by name and order.
     *
     * @param functionCall the part's `functionCall` object
     * @return the call, with its arguments already structured
     */
    fun toolCallOf(functionCall: JSONObject): ToolCallRequest {
        val name = functionCall.optString("name")
        val args = mutableMapOf<String, Any>()
        functionCall.optJSONObject("args")?.let { declared ->
            for (key in declared.keys()) args[key] = declared.get(key)
        }
        val id = functionCall.optString("id").ifEmpty { SYNTHETIC_PREFIX + syntheticIds.incrementAndGet() }
        return ToolCallRequest(id, name, args)
    }

    /**
     * The model turn [parts] make, to keep with [calls] so their results can be sent back paired;
     * null when nothing was called. A text part that is empty and carries no signature is left
     * out, as Gemini refuses an empty text part; every other part is kept exactly as received.
     *
     * @param parts every part the turn streamed, in order
     * @param calls the calls those parts carried, in order
     */
    fun savedTurn(parts: List<JSONObject>, calls: List<ToolCallRequest>): CallLedger.SavedTurn? {
        if (calls.isEmpty()) return null
        val kept = JSONArray()
        for (part in parts) {
            val emptyText = part.length() == 1 && part.has("text") && part.optString("text").isEmpty()
            if (!emptyText) kept.put(part)
        }
        return CallLedger.SavedTurn(kept, calls.map { it.callId to it.name })
    }

    /**
     * The `functionDeclarations` array for [tools].
     *
     * @param tools the tools to declare
     * @return one declaration per tool, parameters omitted unless the tool names arguments
     */
    fun functionDeclarations(tools: List<ToolDefinition>): JSONArray {
        val declarations = JSONArray()
        for (tool in tools) {
            val declaration = JSONObject()
                .put("name", tool.name)
                .put("description", tool.description.orEmpty())
            val schema = tool.parametersSchema?.takeIf { it.isNotEmpty() }
            // A list of types (the SQLite debugger's `args`, "array or object") has no form in the
            // `parameters` subset: schemaJson would drop the type, and the model then sends the
            // value as a JSON string the server refuses. Such a tool goes as plain JSON Schema.
            val key = if (schema != null && hasTypeList(schema)) "parametersJsonSchema" else "parameters"
            val parameters = schema?.let { if (key == "parameters") schemaJson(it) else jsonSchemaJson(it) }
            // Only when it names arguments: Gemini rejects an OBJECT with no properties outright
            // ("should be non-empty for OBJECT type"), which fails the whole request, every tool
            // in it included. A tool that names none is declared the way a no-arg tool is.
            if (parameters != null && namesProperties(parameters)) {
                declaration.put(key, parameters)
            }
            declarations.put(declaration)
        }
        return declarations
    }

    /** Whether [schema], or any schema nested in it, gives `type` as a list. */
    private fun hasTypeList(schema: Map<*, *>): Boolean =
        schema["type"] is Collection<*> ||
            (schema["items"] as? Map<*, *>)?.let(::hasTypeList) == true ||
            (schema["properties"] as? Map<*, *>)?.values?.any { it is Map<*, *> && hasTypeList(it) } == true

    /**
     * [schema] as the JSON Schema `parametersJsonSchema` takes, which keeps a list of types.
     *
     * A free-form object is still declared as JSON text, as [declarable] does: Gemini sends `{}`
     * for an object whose keys the schema neither names nor types with `additionalProperties`.
     *
     * @param schema the tool's JSON Schema, as [ToolDefinition] carries it
     * @return the schema to declare
     */
    fun jsonSchemaJson(schema: Map<*, *>): JSONObject {
        val json = JSONObject()
        for ((name, value) in schema) {
            json.put(
                name.toString(),
                when {
                    name == "properties" && value is Map<*, *> ->
                        JSONObject().apply {
                            for ((property, sub) in value) {
                                if (sub is Map<*, *>) put(property.toString(), jsonSchemaJson(sub))
                            }
                        }
                    name == "items" && value is Map<*, *> -> jsonSchemaJson(value)
                    else -> JSONObject.wrap(value)
                },
            )
        }
        val freeform = json.optString("type") == "object" && !namesProperties(json) && !json.has("additionalProperties")
        if (!freeform) return json
        val description = json.optString("description").trim()
        return JSONObject().put("type", "string").put("description", (description + AS_JSON_TEXT).trim())
    }

    /** Whether [schema] declares at least one property, which an OBJECT must for Gemini. */
    private fun namesProperties(schema: JSONObject): Boolean =
        (schema.optJSONObject("properties")?.length() ?: 0) > 0

    /**
     * [schema] in a form Gemini will accept as one argument.
     *
     * An object whose keys are not known ahead of time cannot be declared as an OBJECT here at
     * all, so it is declared as the JSON text the model should write instead — which every caller
     * of this protocol already accepts for such an argument.
     *
     * @param schema one property's schema, already converted.
     * @return the schema to declare, unchanged unless it is a propertyless object.
     */
    private fun declarable(schema: JSONObject): JSONObject {
        if (schema.optString("type") != TYPE_OBJECT || namesProperties(schema)) return schema
        val description = schema.optString("description").trim()
        return JSONObject()
            .put("type", TYPE_STRING)
            .put("description", (description + AS_JSON_TEXT).trim())
    }

    /**
     * Converts a JSON Schema to the OpenAPI subset Gemini accepts.
     *
     * Only the keywords Gemini documents survive: anything else (`additionalProperties`, `$ref`,
     * `oneOf`) is rejected outright by the API, and a contributed tool is free to carry them.
     *
     * @param schema the tool's JSON Schema, as [ToolDefinition] carries it
     * @return the equivalent Gemini schema
     */
    fun schemaJson(schema: Map<*, *>): JSONObject {
        val json = JSONObject()
        // Gemini's Type is an enum, so its values are upper case; JSON Schema writes them lower.
        (schema["type"] as? String)?.let { json.put("type", it.uppercase()) }
        (schema["description"] as? String)?.let { json.put("description", it) }
        (schema["format"] as? String)?.let { json.put("format", it) }
        (schema["enum"] as? Collection<*>)?.let { values ->
            json.put("enum", JSONArray().apply { values.forEach { put(it.toString()) } })
        }
        // Through declarable() like a property: an array of free-form objects is as propertyless
        // as a free-form property, and Gemini answers the same 400.
        (schema["items"] as? Map<*, *>)?.let { json.put("items", declarable(schemaJson(it))) }
        (schema["properties"] as? Map<*, *>)?.let { properties ->
            val rendered = JSONObject()
            for ((name, value) in properties) {
                if (value is Map<*, *>) rendered.put(name.toString(), declarable(schemaJson(value)))
            }
            if (rendered.length() > 0) json.put("properties", rendered)
        }
        (schema["required"] as? Collection<*>)?.let { required ->
            if (required.isNotEmpty()) {
                json.put("required", JSONArray().apply { required.forEach { put(it.toString()) } })
            }
        }
        return json
    }
}
