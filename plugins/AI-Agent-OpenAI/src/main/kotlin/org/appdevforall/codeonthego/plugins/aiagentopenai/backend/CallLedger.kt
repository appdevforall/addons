package org.appdevforall.codeonthego.plugins.aiagentopenai.backend

/**
 * The assistant turns this backend reported calls from, keyed by each call's id, so the request
 * after the calls can send the turn back with its `tool_calls` and one `tool` message per result
 * (ADFA-7340). AI Core's history holds only text and ids: without this the results went back as
 * user text, and the model took its own result for the user's words.
 *
 * In memory only: a restored chat, a process death or another backend misses, and that group of
 * results falls back to text. Thread-safe.
 *
 * @param capacity the most ids kept; the oldest go first
 */
internal class CallLedger(private val capacity: Int = DEFAULT_CAPACITY) {

    /**
     * One call as the server sent it.
     *
     * @property arguments the arguments string exactly as streamed
     */
    data class SavedCall(val id: String, val name: String, val arguments: String)

    /**
     * One assistant turn that called tools.
     *
     * @property text the reply text it streamed; blank goes back as a null `content`
     * @property calls its calls, in the order the server sent them
     */
    class SavedTurn(val text: String, val calls: List<SavedCall>)

    private val byId = object : LinkedHashMap<String, SavedTurn>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SavedTurn>?) = size > capacity
    }

    /** Keeps [turn] under each of its calls' ids. */
    @Synchronized
    fun record(turn: SavedTurn) {
        for (call in turn.calls) byId[call.id] = turn
    }

    /** The turn that made the call [id], or null when this backend does not hold it. */
    @Synchronized
    fun turn(id: String): SavedTurn? = byId[id]

    companion object {
        /** Far more calls than one conversation's request carries. */
        const val DEFAULT_CAPACITY = 512
    }
}
