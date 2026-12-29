package org.appdevforall.codeonthego.plugins.aicore.models

import java.util.UUID

/**
 * Status of a chat message.
 */
enum class MessageStatus {
    /** Message successfully sent/received */
    SENT,
    /** Message is being generated */
    LOADING,
    /** Message generation failed */
    ERROR,
    /** Message generation completed */
    COMPLETED
}

/**
 * Sender of a chat message.
 */
enum class Sender {
    /** Message from the user */
    USER,
    /** Message from the AI agent */
    AGENT,
    /** System notification message */
    SYSTEM,
    /** Tool execution message */
    TOOL
}

/**
 * Represents a single chat message in the conversation.
 */
data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val sender: Sender,
    var status: MessageStatus = MessageStatus.SENT,
    val timestamp: Long = System.currentTimeMillis(),
    val durationMs: Long? = null,
    /**
     * The turn the model's history keeps for this bubble, when that differs from [text] (which
     * holds the rendered bubble, e.g. a localized "the action failed"): what the model wrote, then
     * the answer of a native respond that ended the run. Null on a message stored before this
     * existed, and on every turn the two agree on.
     */
    val historyText: String? = null,
    /**
     * What each tool call of the run asked and got back, on the run's activity row only; see
     * [org.appdevforall.codeonthego.plugins.aicore.viewmodel.AgentActivity.logEntry]. Never sent to the model.
     */
    val toolLog: String? = null,
    /**
     * Whether this row only reports that the backend is not configured yet. The chat drops those
     * once the backend answers as ready, so a key saved afterwards leaves no stranded warning
     * behind. False for every message stored before this field existed.
     */
    val isSetupError: Boolean = false,
    /**
     * Whether this run error is fixed in the backend's settings (a refused key, billing, a model the
     * account lacks), so it offers Open settings, not Retry. Unlike [isSetupError] it is never dropped,
     * since the backend answers as ready all along. False for every message stored before this existed.
     */
    val isSettingsError: Boolean = false,
    /**
     * Whether this tool error row reports a call the user denied, the one tool failure that offers
     * Retry. False for every message stored before this field existed.
     */
    val isDenial: Boolean = false,
    /**
     * Absolute paths of the context files attached when this user prompt was sent, so Edit can put
     * the same chips back. Null on every other message, and on a prompt stored before this existed.
     */
    val contextFiles: List<String>? = null,
    /**
     * The message this one follows, set only on messages kept in ChatSession.otherBranches; null
     * there means it opens the chat. On the branch on screen, order alone says what follows what.
     */
    val parentId: String? = null
)
