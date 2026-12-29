package org.appdevforall.codeonthego.plugins.aiagentgemini.backend

import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage
import org.json.JSONArray
import org.json.JSONObject

/**
 * The model turns this backend reported calls from, kept as received (`thoughtSignature` included)
 * and keyed by each call's id, so the request after the calls can send the turn back with one
 * `functionResponse` per call (ADFA-7340). AI Core's history holds only text and ids: without this
 * the results went back as user text, and the model took its own result for the user's words.
 *
 * In memory only: a restored chat, a process death or another backend misses, and that group of
 * results falls back to text. Thread-safe.
 *
 * @param capacity the most ids kept; the oldest go first
 */
internal class CallLedger(private val capacity: Int = DEFAULT_CAPACITY) {

    /**
     * One model turn that called tools.
     *
     * @property parts the turn's parts, in the order they streamed
     * @property calls each `functionCall` part's id and name, in order; an id
     *   [GeminiToolProtocol.isSynthetic] stands in for one Gemini did not send
     */
    class SavedTurn(val parts: JSONArray, val calls: List<Pair<String, String>>)

    private val byId = object : LinkedHashMap<String, SavedTurn>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SavedTurn>?) = size > capacity
    }

    /** Keeps [turn] under each of its calls' ids. */
    @Synchronized
    fun record(turn: SavedTurn) {
        for ((id, _) in turn.calls) byId[id] = turn
    }

    /** The turn that made the call [id], or null when this backend does not hold it. */
    @Synchronized
    fun turn(id: String): SavedTurn? = byId[id]

    companion object {
        /** Far more calls than one conversation's request carries. */
        const val DEFAULT_CAPACITY = 512
    }
}

/**
 * The `contents[]` of a request, with how its tool results went.
 *
 * @property nativeHits groups of results sent as `functionCall`/`functionResponse` pairs
 * @property nativeMisses groups the ledger could not pair, sent as user text
 */
internal data class GeminiContents(val contents: JSONArray, val nativeHits: Int, val nativeMisses: Int) {

    companion object {

        private const val ROLE_USER = "user"
        private const val ROLE_MODEL = "model"

        /** One content while it is assembled. */
        private class Turn(val role: String) {
            val text = StringBuilder()

            /** Native parts: a model turn as received, or a user turn's `functionResponse` parts. */
            var parts: JSONArray? = null

            fun addText(piece: String) {
                if (text.isNotEmpty()) text.append("\n\n")
                text.append(piece)
            }

            /** Native parts first, then any text as one part after them, as Gemini wants it. */
            fun json(): JSONObject {
                val out = JSONArray()
                parts?.let { for (i in 0 until it.length()) out.put(it.get(i)) }
                if (parts == null || text.isNotBlank()) out.put(JSONObject().put("text", text.toString()))
                return JSONObject().put("role", role).put("parts", out)
            }
        }

        /**
         * Maps the conversation onto `contents[]`.
         *
         * Consecutive same-role turns are merged into one content, because the transcript does not
         * always alternate. A run of TOOL turns whose every id [ledger] holds, all from one saved
         * turn that made exactly those calls, goes as a real pair: that turn, thought signatures
         * as received, takes the place of the ASSISTANT turn before the results (AI Core's text of
         * the call), and a user content carries one `functionResponse` per call, any user text
         * after them. Any other run goes as user text, as before. A stand-in id is left out of the
         * response, as Gemini sent none.
         *
         * The system prompt is not one of these turns: it goes as the request's `systemInstruction`.
         *
         * @param history the conversation so far, oldest first
         * @param prompt the current user turn, appended last; blank adds none
         * @param ledger the saved turn that made a call, by id; null sends every result as text
         */
        fun build(
            history: List<ChatMessage>,
            prompt: String,
            ledger: ((String) -> CallLedger.SavedTurn?)? = null,
        ): GeminiContents {
            val turns = mutableListOf<Turn>()
            var hits = 0
            var misses = 0

            fun add(role: String, text: String) {
                val last = turns.lastOrNull()
                if (last != null && last.role == role) last.addText(text) else turns += Turn(role).apply { addText(text) }
            }

            var i = 0
            while (i < history.size) {
                val msg = history[i]
                if (msg.role == ChatMessage.Role.TOOL) {
                    var end = i
                    while (end < history.size && history[end].role == ChatMessage.Role.TOOL) end++
                    val group = history.subList(i, end)
                    val saved = ledger?.let { savedTurn(group, it) }
                    if (saved != null) {
                        hits++
                        pair(turns, saved, group)
                    } else {
                        if (ledger != null) misses++
                        group.forEach { add(ROLE_USER, it.content) }
                    }
                    i = end
                    continue
                }
                val role = when (msg.role) {
                    ChatMessage.Role.ASSISTANT -> ROLE_MODEL
                    // Gemini has no system role; a mid-conversation system note goes as a user turn.
                    else -> ROLE_USER
                }
                add(role, msg.content)
                i++
            }
            // A run that ends on results sends an empty prompt: merged into them it would add an
            // empty text part, which Gemini refuses, or trailing blank lines.
            if (prompt.isNotBlank() || turns.lastOrNull()?.role != ROLE_USER) add(ROLE_USER, prompt)

            val contents = JSONArray()
            for (turn in turns) contents.put(turn.json())
            return GeminiContents(contents, hits, misses)
        }

        /** The saved turn [group] answers, or null unless one turn made exactly the group's calls. */
        private fun savedTurn(group: List<ChatMessage>, ledger: (String) -> CallLedger.SavedTurn?): CallLedger.SavedTurn? {
            val ids = group.map { it.toolCallId ?: return null }
            if (ids.toSet().size != ids.size) return null
            val saved = ledger(ids.first()) ?: return null
            if (ids.any { ledger(it) !== saved }) return null
            return saved.takeIf { it.calls.map { (id, _) -> id }.toSet() == ids.toSet() }
        }

        /** Puts [saved] in place of the ASSISTANT turn before [group], then its responses, in call order. */
        private fun pair(turns: MutableList<Turn>, saved: CallLedger.SavedTurn, group: List<ChatMessage>) {
            val last = turns.lastOrNull()
            val model = if (last?.role == ROLE_MODEL) last else Turn(ROLE_MODEL).also { turns += it }
            model.text.setLength(0)
            model.parts = saved.parts
            val byId = group.associateBy { it.toolCallId }
            val responses = JSONArray()
            for ((id, name) in saved.calls) {
                val response = JSONObject().put("name", name)
                    .put("response", JSONObject().put("result", byId.getValue(id).content))
                if (!GeminiToolProtocol.isSynthetic(id)) response.put("id", id)
                responses.put(JSONObject().put("functionResponse", response))
            }
            turns += Turn(ROLE_USER).apply { parts = responses }
        }

        /**
         * The shape of [contents] for a log line: each content's role and its parts' kinds, never
         * their content, e.g. `user:text model:functionCall user:functionResponse`.
         */
        fun shape(contents: JSONArray): String =
            (0 until contents.length()).joinToString(" ") { index ->
                val content = contents.getJSONObject(index)
                val parts = content.optJSONArray("parts") ?: JSONArray()
                val kinds = (0 until parts.length()).joinToString(",") { p ->
                    val part = parts.getJSONObject(p)
                    val kind = part.keys().asSequence().firstOrNull { it != "thoughtSignature" && it != "thought" } ?: "?"
                    if (part.has("thoughtSignature")) "$kind+signature" else kind
                }
                "${content.optString("role")}:$kinds"
            }
    }
}
