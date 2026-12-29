package org.appdevforall.codeonthego.plugins.aiagentopenai.backend

import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.LlmConfig
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ToolDefinition
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds `chat/completions` request bodies.
 *
 * Pure — no Android types and no network — so the request shape, which is the thing a server 400s
 * over, is unit-testable. `chat/completions` and not `responses`: it is the protocol every
 * compatible server implements, which is the whole point of one backend for all of them.
 */
internal object OpenAiRequestBuilder {

    private const val ROLE_SYSTEM = "system"
    private const val ROLE_USER = "user"
    private const val ROLE_ASSISTANT = "assistant"

    private const val ROLE_TOOL = "tool"

    /**
     * Maps the conversation onto a real `messages[]` array, every tool result as a `user` turn.
     *
     * The system prompt leads as its own `system` turn — unlike the Gemini transport, which has no
     * system role and fakes one with a user turn.
     *
     * @param history the conversation so far, oldest first
     * @param prompt the current user turn, appended last; blank adds none after a history
     * @param systemPrompt the system prompt, or null to send none
     * @return the `messages[]` array
     */
    fun messages(
        history: List<ChatMessage>,
        prompt: String,
        systemPrompt: String?,
    ): JSONArray = paired(history, prompt, systemPrompt, null).messages

    /**
     * The `messages[]` of a request, with how its tool results went.
     *
     * @property nativeHits groups of results sent as `tool_calls` and `tool` messages
     * @property nativeMisses groups the ledger could not pair, sent as `user` turns
     */
    data class Messages(val messages: JSONArray, val nativeHits: Int, val nativeMisses: Int)

    /**
     * Maps the conversation onto `messages[]`, pairing tool results with their calls where it can.
     *
     * A run of TOOL turns whose every id [ledger] holds, all from one saved turn that made exactly
     * those calls, goes as a real pair: an `assistant` message with that turn's text (or a null
     * `content`) and its `tool_calls`, in place of the ASSISTANT turn before the results (AI Core's
     * text of the call), then one `tool` message per result, in call order. Any other run goes as
     * `user` turns, as before: a `tool` role is only legal after the `tool_calls` it answers.
     *
     * @param history the conversation so far, oldest first
     * @param prompt the current user turn, appended last; blank adds none after a history
     * @param systemPrompt the system prompt, or null to send none
     * @param ledger the saved turn that made a call, by id; null sends every result as text
     */
    fun paired(
        history: List<ChatMessage>,
        prompt: String,
        systemPrompt: String?,
        ledger: ((String) -> CallLedger.SavedTurn?)?,
    ): Messages {
        val messages = JSONArray()
        var hits = 0
        var misses = 0
        systemPrompt?.takeIf { it.isNotBlank() }?.let {
            messages.put(message(ROLE_SYSTEM, it))
        }
        var i = 0
        while (i < history.size) {
            val entry = history[i]
            if (entry.role == ChatMessage.Role.TOOL) {
                var end = i
                while (end < history.size && history[end].role == ChatMessage.Role.TOOL) end++
                val group = history.subList(i, end)
                val saved = ledger?.let { savedTurn(group, it) }
                if (saved != null) {
                    hits++
                    pair(messages, saved, group)
                } else {
                    if (ledger != null) misses++
                    group.forEach { messages.put(message(ROLE_USER, it.content)) }
                }
                i = end
                continue
            }
            val role = when (entry.role) {
                ChatMessage.Role.ASSISTANT -> ROLE_ASSISTANT
                ChatMessage.Role.SYSTEM -> ROLE_SYSTEM
                else -> ROLE_USER
            }
            messages.put(message(role, entry.content))
            i++
        }
        // A run that ends on results sends an empty prompt; an empty user turn would follow them.
        if (prompt.isNotBlank() || history.isEmpty()) messages.put(message(ROLE_USER, prompt))
        return Messages(messages, hits, misses)
    }

    /** The saved turn [group] answers, or null unless one turn made exactly the group's calls. */
    private fun savedTurn(group: List<ChatMessage>, ledger: (String) -> CallLedger.SavedTurn?): CallLedger.SavedTurn? {
        val ids = group.map { it.toolCallId ?: return null }
        if (ids.toSet().size != ids.size) return null
        val saved = ledger(ids.first()) ?: return null
        if (ids.any { ledger(it) !== saved }) return null
        return saved.takeIf { it.calls.map { call -> call.id }.toSet() == ids.toSet() }
    }

    /** Puts [saved] in place of the assistant turn before [group], then one `tool` message per result. */
    private fun pair(messages: JSONArray, saved: CallLedger.SavedTurn, group: List<ChatMessage>) {
        val last = messages.length() - 1
        if (last >= 0 && messages.getJSONObject(last).optString("role") == ROLE_ASSISTANT) messages.remove(last)
        val toolCalls = JSONArray()
        for (call in saved.calls) {
            toolCalls.put(
                JSONObject()
                    .put("id", call.id)
                    .put("type", "function")
                    .put("function", JSONObject().put("name", call.name).put("arguments", call.arguments)),
            )
        }
        messages.put(
            JSONObject()
                .put("role", ROLE_ASSISTANT)
                .put("content", saved.text.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
                .put("tool_calls", toolCalls),
        )
        val byId = group.associateBy { it.toolCallId }
        for (call in saved.calls) {
            messages.put(
                JSONObject().put("role", ROLE_TOOL).put("tool_call_id", call.id).put("content", byId.getValue(call.id).content),
            )
        }
    }

    /**
     * The shape of [messages] for a log line: each message's role, with `+tool_calls` where it has
     * them, never its content, e.g. `system user assistant+tool_calls tool`.
     */
    fun shape(messages: JSONArray): String =
        (0 until messages.length()).joinToString(" ") { index ->
            val message = messages.getJSONObject(index)
            message.optString("role") + if (message.has("tool_calls")) "+tool_calls" else ""
        }

    /**
     * Builds the request body for [messages].
     *
     * @param model the model id to request
     * @param stream true to ask for the SSE token stream
     * @param config supplies the token cap, temperature and any tool the turn must call
     * @param tuning decides which optional parameters are sent at all
     * @param tools the tools to declare; omitted from the body when empty
     * @return the request JSON
     */
    fun body(
        messages: JSONArray,
        model: String,
        stream: Boolean,
        config: LlmConfig,
        tuning: RequestTuning,
        tools: List<ToolDefinition> = emptyList(),
    ): JSONObject {
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("stream", stream)

        // Declared, not described in the prompt: the arguments then arrive already structured, so
        // a file whose contents carry quotes or newlines can no longer break the call (ADFA-5410).
        if (tools.isNotEmpty()) {
            body.put("tools", OpenAiToolProtocol.toolsArray(tools))
            val choice = OpenAiToolProtocol.requiredToolChoice(config, tools)
            if (choice != null && tuning.sendToolChoice) body.put(RequestTuning.TOOL_CHOICE, choice)
        }

        if (config.maxTokens > 0) {
            body.put(tuning.tokenParam, config.maxTokens)
        }
        if (tuning.sendTemperature) {
            body.put(RequestTuning.TEMPERATURE, config.temperature.toDouble())
        }
        config.stopSequences
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?.let { body.put("stop", JSONArray(it)) }

        return body
    }

    /** One `{role, content}` turn. */
    private fun message(role: String, content: String): JSONObject =
        JSONObject().put("role", role).put("content", content)
}
