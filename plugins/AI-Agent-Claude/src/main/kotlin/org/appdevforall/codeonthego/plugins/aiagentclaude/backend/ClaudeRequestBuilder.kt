package org.appdevforall.codeonthego.plugins.aiagentclaude.backend

import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.LlmConfig
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ToolDefinition
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds Messages API request bodies.
 *
 * Pure — no Android types and no network — so the request shape, which is the thing the API 400s
 * over, is unit-testable.
 */
internal object ClaudeRequestBuilder {

    private const val ROLE_USER = "user"
    private const val ROLE_ASSISTANT = "assistant"

    /**
     * Stands in for a conversation that would otherwise open on an assistant turn, which the API
     * refuses. Only reachable from a history the caller trimmed mid-exchange.
     */
    private const val LEADING_USER_TURN = "(Earlier conversation omitted.)"

    /**
     * Output budget for a streamed turn, which is the agent's: thinking counts against
     * `max_tokens`, so the 4096 AI Core asks for would cut a turn off mid-thought. Held at each
     * model's own cap.
     */
    const val STREAMING_MAX_TOKENS = ClaudeModelTraits.MAX_OUTPUT_CEILING

    /**
     * Least budget for a turn that is not streamed, on a model that thinks whether asked to or
     * not: a 512-token chat title would otherwise be spent before the reply began. Other models
     * get exactly the caller's budget, since these are small jobs that asked for a small answer.
     */
    const val BLOCKING_THINKING_FLOOR = 4_096

    /**
     * Effort for a streamed turn. Claude Opus 5.5 defaults to `medium`; an agent that edits and
     * builds a project is the workload `high` exists for.
     */
    const val STREAMING_EFFORT = "high"

    /**
     * Effort for a turn that is not streamed: titles and inline suggestions, which want a quick
     * short answer, and on Opus 5.5 effort is the only way to keep its thinking short.
     */
    const val BLOCKING_EFFORT = "low"

    /**
     * The conversation split into what the Messages API takes: a top-level `system` string and a
     * `messages[]` array of alternating turns.
     *
     * @property system the system prompt plus any SYSTEM turns from the history, or null
     * @property messages the turns, opening on `user` and alternating
     * @property nativeHits groups of tool results sent as `tool_use`/`tool_result` pairs
     * @property nativeMisses groups of tool results the ledger could not pair, sent as user text
     */
    data class Conversation(
        val system: String?,
        val messages: JSONArray,
        val nativeHits: Int = 0,
        val nativeMisses: Int = 0,
    )

    /** One `messages[]` entry while it is assembled. */
    private class Turn(val role: String) {
        val text = StringBuilder()

        /** Native blocks: an assistant's saved message, or a user turn's `tool_result` blocks. */
        var blocks: JSONArray? = null

        fun addText(piece: String) {
            if (text.isNotEmpty()) text.append("\n\n")
            text.append(piece)
        }

        /**
         * The turn's `content`: a string for a text turn, so the text path is sent as before; else
         * its blocks, then any text as a text block after them, which is where the API wants it.
         */
        fun content(dropThinking: Boolean): Any {
            val native = blocks ?: return text.toString()
            val out = JSONArray()
            for (i in 0 until native.length()) {
                val block = native.getJSONObject(i)
                if (dropThinking && block.optString("type") in THINKING_TYPES) continue
                out.put(block)
            }
            if (text.isNotBlank()) out.put(JSONObject().put("type", "text").put("text", text.toString()))
            return out
        }
    }

    private val THINKING_TYPES = setOf("thinking", "redacted_thinking")

    /**
     * Maps the conversation onto the Messages API's shape.
     *
     * A run of TOOL turns whose every id [ledger] holds, all from one saved message that made exactly
     * those calls, goes as a real pair: that message, thinking and signatures as received, takes the
     * place of the ASSISTANT turn before the results (AI Core's text of the call), and a user turn
     * opens with one `tool_result` per call, any user text after them. Any other run of results goes
     * as user text, as before: the API rejects a `tool_result` without its `tool_use`. Thinking is
     * sent only for the turn in progress, the calls after the last user turn that carries text (a
     * new prompt merged after a previous run's `tool_result` blocks counts): earlier turns' thinking
     * may be left out, and their prefix (the system prompt, which carries the time) changes between
     * runs, which a model with preserved thinking refuses.
     *
     * Runs of same-role turns are merged into one; blank turns are dropped, since the API refuses an
     * empty text block. SYSTEM turns join the top-level system prompt: the API has no system role
     * inside `messages[]` that every model accepts.
     *
     * @param history the conversation so far, oldest first
     * @param prompt the current user turn, appended last; blank adds none
     * @param systemPrompt the system prompt, or null to send none
     * @param ledger the saved message that made a call, by `tool_use` id; null sends every result
     *   as text, as a request that declares no tools must
     */
    fun conversation(
        history: List<ChatMessage>,
        prompt: String,
        systemPrompt: String?,
        ledger: ((String) -> JSONArray?)? = null,
    ): Conversation {
        val system = StringBuilder(systemPrompt?.trim().orEmpty())
        val turns = mutableListOf<Turn>()
        var hits = 0
        var misses = 0
        // The last user turn given text: where the turn in progress starts.
        var current: Turn? = null

        fun append(role: String, text: String) {
            if (text.isBlank()) return
            val last = turns.lastOrNull()
            if (last != null && last.role == role) last.addText(text) else turns += Turn(role).apply { addText(text) }
            if (role == ROLE_USER) current = turns.last()
        }

        var i = 0
        while (i < history.size) {
            val entry = history[i]
            if (entry.role == ChatMessage.Role.TOOL) {
                var end = i
                while (end < history.size && history[end].role == ChatMessage.Role.TOOL) end++
                val group = history.subList(i, end)
                val saved = ledger?.let { savedCall(group, it) }
                if (saved != null) {
                    hits++
                    pair(turns, saved, group)
                } else {
                    if (ledger != null) misses++
                    group.forEach { append(ROLE_USER, it.content) }
                }
                i = end
                continue
            }
            when (entry.role) {
                ChatMessage.Role.USER, ChatMessage.Role.TOOL -> append(ROLE_USER, entry.content)
                ChatMessage.Role.ASSISTANT -> append(ROLE_ASSISTANT, entry.content)
                ChatMessage.Role.SYSTEM -> if (entry.content.isNotBlank()) {
                    if (system.isNotEmpty()) system.append("\n\n")
                    system.append(entry.content.trim())
                }
            }
            i++
        }
        append(ROLE_USER, prompt)

        if (turns.firstOrNull()?.role == ROLE_ASSISTANT) {
            turns.add(0, Turn(ROLE_USER).apply { addText(LEADING_USER_TURN) })
        }
        // A conversation must end on the user: current models reject an assistant prefill. Only
        // a blank prompt after an assistant turn reaches this, and that is a caller asking for
        // nothing, so the request fails here with the reason rather than as an opaque 400.
        require(turns.lastOrNull()?.role == ROLE_USER) { "nothing to send: the last turn is not the user's" }

        val start = current?.let(turns::indexOf) ?: -1
        val messages = JSONArray()
        turns.forEachIndexed { index, turn ->
            messages.put(JSONObject().put("role", turn.role).put("content", turn.content(dropThinking = index < start)))
        }
        return Conversation(system.toString().takeIf { it.isNotBlank() }, messages, hits, misses)
    }

    /**
     * The saved message [group] answers, or null unless one message made exactly the group's calls:
     * a provider refuses a call without a result, and a result without its call.
     */
    private fun savedCall(group: List<ChatMessage>, ledger: (String) -> JSONArray?): JSONArray? {
        val ids = group.map { it.toolCallId ?: return null }
        if (ids.toSet().size != ids.size) return null
        val saved = ledger(ids.first()) ?: return null
        if (ids.any { ledger(it) !== saved }) return null
        val called = (0 until saved.length()).map { saved.getJSONObject(it) }
            .filter { it.optString("type") == "tool_use" }
            .map { it.optString("id") }
        return saved.takeIf { called.toSet() == ids.toSet() }
    }

    /** Puts [saved] in place of the ASSISTANT turn before [group], then a turn of its results. */
    private fun pair(turns: MutableList<Turn>, saved: JSONArray, group: List<ChatMessage>) {
        val last = turns.lastOrNull()
        val assistant = if (last?.role == ROLE_ASSISTANT) last else Turn(ROLE_ASSISTANT).also { turns += it }
        assistant.text.setLength(0)
        assistant.blocks = saved
        val results = JSONArray()
        for (result in group) {
            val block = JSONObject().put("type", "tool_result").put("tool_use_id", result.toolCallId)
            if (result.content.isNotEmpty()) block.put("content", result.content)
            results.put(block)
        }
        turns += Turn(ROLE_USER).apply { blocks = results }
    }

    /**
     * The shape of [messages] for a log line: each turn's role and its blocks' types, never their
     * content, e.g. `user:text assistant:thinking,tool_use user:tool_result`.
     */
    fun shape(messages: JSONArray): String =
        (0 until messages.length()).joinToString(" ") { index ->
            val message = messages.getJSONObject(index)
            val content = message.opt("content")
            val types = if (content is JSONArray) {
                (0 until content.length()).joinToString(",") { content.getJSONObject(it).optString("type") }
            } else {
                "text"
            }
            "${message.optString("role")}:$types"
        }

    /**
     * Builds the request body for [conversation].
     *
     * A streamed turn is the agent's, so it asks for adaptive thinking where the model takes it:
     * on Opus 4.x and Sonnet 4.6 an omitted `thinking` means none at all, and the agent would run
     * without reasoning. A turn that is not streamed sends no `thinking`, so those models answer
     * a small job directly; the 5.x models think regardless, which [maxTokens] makes room for.
     * No `temperature` is ever sent: it is a 400 on current Opus and Sonnet models. The caller's
     * `required_tool` is not honoured either: forcing a call with `tool_choice` is a 400 on
     * current models, and the contract lets a backend that cannot force one ignore it.
     *
     * @param model the model id to request
     * @param stream true to ask for the event stream, i.e. an agent turn
     * @param config supplies the token cap and stop sequences. A whitespace-only stop sequence is
     *   dropped, because the API rejects it with a 400, so it no longer cuts the reply
     * @param tools the tools to declare; omitted from the body when empty
     * @param known what the live catalog says [model] accepts, or null when it says nothing
     */
    fun body(
        conversation: Conversation,
        model: String,
        stream: Boolean,
        config: LlmConfig,
        tools: List<ToolDefinition> = emptyList(),
        known: ModelCapabilities? = null,
    ): JSONObject {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", maxTokens(config, model, stream, known))
            .put("messages", conversation.messages)
        if (stream) body.put("stream", true)
        conversation.system?.let { body.put("system", it) }

        // Declared, not described in the prompt: the input then arrives already structured, so a
        // file whose contents carry quotes or newlines can no longer break the call (ADFA-5410).
        if (tools.isNotEmpty()) body.put("tools", ClaudeToolProtocol.toolsArray(tools))

        // Caches everything up to the last turn, so an agent run re-sends its system prompt and
        // tool list at cache-read price. A prefix too short to cache is simply not cached.
        body.put("cache_control", JSONObject().put("type", "ephemeral"))

        if (stream && ClaudeModelTraits.supportsAdaptiveThinking(model, known)) {
            body.put("thinking", JSONObject().put("type", "adaptive"))
        }
        if (ClaudeModelTraits.supportsEffort(model, known)) {
            body.put(
                "output_config",
                JSONObject().put("effort", if (stream) STREAMING_EFFORT else BLOCKING_EFFORT),
            )
        }
        if (ClaudeModelTraits.supportsServerFallback(model)) {
            // A safety classifier can decline a benign coding request; this re-runs it on the
            // model the API picks for that category instead of ending the turn.
            body.put("fallbacks", "default")
        }

        config.stopSequences
            ?.filter { it.isNotBlank() }
            ?.takeIf { it.isNotEmpty() }
            ?.let { body.put("stop_sequences", JSONArray(it)) }

        return body
    }

    /**
     * The `anthropic-beta` header values [model]'s requests need, empty when none.
     *
     * Paired with [body] on purpose: a parameter sent without its beta is a 400, and so is a beta
     * named for a model that does not take it.
     */
    fun betas(model: String): List<String> =
        if (ClaudeModelTraits.supportsServerFallback(model)) {
            listOf(ClaudeModelTraits.SERVER_FALLBACK_BETA)
        } else {
            emptyList()
        }

    /**
     * The output budget: the agent's full budget for a stream, the caller's own otherwise, raised
     * only where thinking cannot be turned off, and never above what [model] accepts.
     */
    private fun maxTokens(config: LlmConfig, model: String, stream: Boolean, known: ModelCapabilities?): Int {
        val cap = ClaudeModelTraits.outputCap(model, known)
        val wanted = when {
            stream -> STREAMING_MAX_TOKENS
            ClaudeModelTraits.thinksByDefault(model) -> maxOf(config.maxTokens, BLOCKING_THINKING_FLOOR)
            else -> config.maxTokens
        }
        return wanted.coerceIn(1, cap)
    }
}
