package org.appdevforall.codeonthego.plugins.aicore.services

import android.content.Context
import org.appdevforall.codeonthego.plugins.PluginLogger
import org.appdevforall.codeonthego.plugins.aicore.R
import org.appdevforall.codeonthego.plugins.aicore.backends.AiBackend
import org.appdevforall.codeonthego.plugins.aicore.backends.BackendRegistry
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Implementation of LlmInferenceService.
 *
 * Backend-agnostic: it knows no concrete backend type. Backends are contributed by separate plugins
 * (ai-agent-local, ai-agent-gemini, …) that call [registerBackend] on activation, and each optional
 * behaviour — [ToolCallingBackend], [HistoryCapableBackend], [CancellableBackend],
 * [EmbeddingBackend] — is declared by the interface a backend implements, which this asks for by
 * type before calling.
 *
 * @param logger the owning plugin's log, or null in unit tests
 * @param androidContext words a backend that cannot be asked for the chat; null in unit tests
 */
class LlmInferenceServiceImpl(
    private val logger: PluginLogger? = null,
    private val androidContext: Context? = null,
) : LlmInferenceService {

    private val backends = ConcurrentHashMap<String, LlmBackend>()
    @Volatile private var currentGeneration: CompletableFuture<LlmResponse>? = null

    /**
     * Told of every register, unregister, selection and [notifyBackendChanged]. A set, so adding a
     * listener twice is the no-op the contract promises.
     */
    private val backendListeners = CopyOnWriteArraySet<BackendChangeListener>()

    override fun registerBackend(backend: LlmBackend) {
        val id = backend.getId()
        backends[id] = backend
        fireBackendChanged(id)
    }

    override fun unregisterBackend(backendId: String) {
        if (backends.remove(backendId) != null) fireBackendChanged(backendId)
    }

    override fun addBackendChangeListener(listener: BackendChangeListener) {
        backendListeners.add(listener)
    }

    override fun removeBackendChangeListener(listener: BackendChangeListener) {
        backendListeners.remove(listener)
    }

    /**
     * Relays a backend's own change — a key entered, a model loaded or picked — to the listeners.
     * Also how [BackendRegistry.select] reports a new selection, which is a change to the same id.
     *
     * @param backendId the backend that changed; one that is not registered is ignored
     */
    override fun notifyBackendChanged(backendId: String) {
        if (backends.containsKey(backendId)) fireBackendChanged(backendId)
    }

    /**
     * Tells every listener, on the caller's thread and outside any lock, as the contract requires.
     * One that throws is logged and skipped: it is another plugin's code, and must not stop the
     * rest from hearing, nor surface in the backend plugin that reported the change.
     */
    private fun fireBackendChanged(backendId: String) {
        for (listener in backendListeners) {
            try {
                listener.onBackendChanged(backendId)
            } catch (e: Throwable) {
                logger?.error("A backend change listener threw for '$backendId'", e)
            }
        }
    }

    /**
     * Every registered backend, in the order the settings selector lists them.
     *
     * Sorted here rather than left in this map's hash order, so a caller that lists them or takes
     * the first one gets the same answer on every launch instead of an arbitrary backend.
     *
     * @return the registered backends, sorted by display name, tolerating a backend that throws
     *   from its own accessor by sorting it under its id
     */
    override fun getAvailableBackends(): List<LlmBackend> =
        backends.entries
            .sortedBy { (id, backend) -> runCatching { backend.name }.getOrNull() ?: id }
            .map { (_, backend) -> backend }

    override fun getBackend(backendId: String): LlmBackend? {
        return backends[backendId]
    }

    override fun isBackendAvailable(backendId: String): Boolean {
        val backend = backends[backendId]
        return backend != null && backend.isAvailable()
    }

    /** The chat's sentence for [backendId] having no registered backend; technical in unit tests. */
    private fun notInstalled(backendId: String): String =
        androidContext?.getString(R.string.capability_backend_not_installed) ?: "Backend '$backendId' not found"

    /** The chat's sentence for [backend] reporting itself unavailable; technical in unit tests. */
    private fun notReady(backend: LlmBackend): String =
        androidContext?.getString(R.string.error_backend_not_ready, backend.getName())
            ?: "Backend '${backend.getId()}' is not available"

    override fun generateCompletion(prompt: String, config: LlmConfig): CompletableFuture<LlmResponse> {
        val effectiveId = resolveAndStamp(config)
        val backend = backends[effectiveId]
            ?: return CompletableFuture.completedFuture(
                LlmResponse.failure(notInstalled(effectiveId), FailureKind.CONFIGURATION)
            )

        if (!backend.isAvailable()) {
            return CompletableFuture.completedFuture(
                LlmResponse.failure(notReady(backend), FailureKind.CONFIGURATION)
            )
        }

        val future = backend.generate(prompt, config)
        currentGeneration = future
        return future
    }

    override fun generateStreaming(prompt: String, config: LlmConfig, callback: StreamCallback) {
        val effectiveId = resolveAndStamp(config)
        val backend = backends[effectiveId]
        if (backend == null) {
            callback.onError(notInstalled(effectiveId), FailureKind.CONFIGURATION)
            return
        }

        if (!backend.isAvailable()) {
            callback.onError(notReady(backend), FailureKind.CONFIGURATION)
            return
        }

        backend.generateStreaming(prompt, config, callback)
    }

    override fun generateWithHistory(
        history: List<ChatMessage>,
        prompt: String,
        config: LlmConfig
    ): CompletableFuture<LlmResponse> {
        val effectiveId = resolveAndStamp(config)
        val backend = backends[effectiveId]
            ?: return CompletableFuture.completedFuture(
                LlmResponse.failure(notInstalled(effectiveId), FailureKind.CONFIGURATION)
            )

        if (!backend.isAvailable()) {
            return CompletableFuture.completedFuture(
                LlmResponse.failure(notReady(backend), FailureKind.CONFIGURATION)
            )
        }

        val future = backend.generateWithHistory(history, prompt, config)
        currentGeneration = future
        return future
    }

    override fun generateStreamingWithTools(
        prompt: String,
        history: List<ChatMessage>,
        config: LlmConfig,
        tools: List<ToolDefinition>,
        callback: ToolStreamCallback
    ) {
        val effectiveId = resolveAndStamp(config)
        val backend = backends[effectiveId]
        if (backend == null) {
            callback.onError(notInstalled(effectiveId), FailureKind.CONFIGURATION)
            return
        }

        if (!backend.isAvailable()) {
            callback.onError(notReady(backend), FailureKind.CONFIGURATION)
            return
        }

        // Route by what the backend declares it can do, degrading one capability at a time.
        when (backend) {
            is ToolCallingBackend ->
                backend.generateStreamingWithTools(prompt, history, config, tools, callback)

            is HistoryCapableBackend ->
                backend.generateStreamingWithHistory(history, prompt, config, callback.asStream())

            else ->
                backend.generateStreaming(prompt, config, callback.asStream())
        }
    }

    /**
     * Adapts a tool callback to the plain streaming one, for a backend that reports no tool calls.
     *
     * @return a [StreamCallback] forwarding every event to this callback
     */
    private fun ToolStreamCallback.asStream(): StreamCallback = object : StreamCallback {
        override fun onToken(token: String) = this@asStream.onToken(token)
        override fun onComplete(response: LlmResponse) = this@asStream.onComplete(response)
        override fun onError(error: String) = this@asStream.onError(error)
        override fun onError(error: String, kind: LlmInferenceService.FailureKind) =
            this@asStream.onError(error, kind)
    }

    /**
     * Embeds [text] with the backend [backendId] names, resolved exactly as a chat turn is.
     *
     * Embedding is an optional capability, so the resolved backend is asked for it by type: a
     * backend that does not implement [EmbeddingBackend] — which is the local one's permanent
     * answer — is a miss, not a failure, and answers the empty vector. A backend that does embed
     * and then fails completes the future exceptionally instead, because "this backend has no
     * embeddings" and "your key was refused" are different things for the caller to report.
     *
     * Nothing is thrown from the call itself: the caller is another `.cgp`, and an exception
     * crossing that boundary would surface as a crash in whichever plugin happened to ask.
     *
     * @param text the text to embed
     * @param backendId the backend to route to, or [AiBackend.AUTO] for the user's selection
     * @return the vector, an empty one when no embedding-capable backend answered, or a future
     *   completed exceptionally when one tried and failed
     */
    override fun getEmbeddings(text: String, backendId: String): CompletableFuture<FloatArray> {
        val effectiveId = effectiveBackendId(backendId)
        val backend = backends[effectiveId]
        if (backend == null) {
            logger?.warn("Embeddings requested from backend '$effectiveId', which is not registered")
            return noEmbedding()
        }
        if (backend !is EmbeddingBackend) {
            logger?.info("Backend '$effectiveId' does not produce embeddings; returning none")
            return noEmbedding()
        }

        // Thrown rather than reported through the future by a backend that fails before it starts.
        val embedded = try {
            backend.embed(listOf(text))
        } catch (e: Throwable) {
            logger?.error("Backend '$effectiveId' failed to start embedding", e)
            return CompletableFuture<FloatArray>().apply { completeExceptionally(e) }
        }

        return embedded.thenApply { vectors -> vectors.firstOrNull() ?: FloatArray(0) }
    }

    /** The "no embedding available" answer, which is a completed future rather than a failure. */
    private fun noEmbedding(): CompletableFuture<FloatArray> =
        CompletableFuture.completedFuture(FloatArray(0))

    /**
     * Resolves where a request routes and writes that id back into [config], so every entry point
     * hands the backend the id it actually ran on rather than the [AiBackend.AUTO] sentinel.
     *
     * @param config the request's config; its `backendId` is replaced by the resolved id
     * @return the backend id to route to
     */
    private fun resolveAndStamp(config: LlmConfig): String {
        val effectiveId = effectiveBackendId(config.backendId)
        config.backendId = effectiveId
        return effectiveId
    }

    /**
     * Resolves the backend id a request should run on. An explicit id is returned unchanged;
     * [AiBackend.AUTO] resolves to the selected backend the same way the settings screen and the
     * chat's status line resolve it, so all three name one backend.
     *
     * Availability is deliberately not consulted: stepping past an unready backend to another that
     * happens to answer would send the prompt to a provider the user did not choose, so an unready
     * selection has to fail here instead.
     *
     * @param requestedId the id from [LlmConfig.backendId]
     * @return the id to route to, unavailable or not, so the caller's "not found"/"not available"
     *   error names the backend the user actually selected
     */
    private fun effectiveBackendId(requestedId: String): String {
        if (requestedId != AiBackend.AUTO) return requestedId
        val storedId = getPreferredBackendId()
        // Falling back to the stored id keeps the failure naming the backend the user selected,
        // rather than the default one, when its plugin is no longer installed.
        return AiBackend.preferredId(storedId, installedIdsInSelectorOrder())
            ?: storedId
            ?: AiBackend.DEFAULT_ID
    }

    /**
     * Installed ids in the order the settings selector lists them, which is by display name.
     *
     * With nothing stored yet, [AiBackend.preferredId] falls back to the first id offered, so the
     * order decides the answer. Handing it this map's own keys would hand it a hash order, and AUTO
     * would route to a backend other than the one the selector and the chat's status line name.
     *
     * @return every registered id, sorted by display name, tolerating a backend that throws from
     *   its own accessor by sorting it under its id
     */
    private fun installedIdsInSelectorOrder(): List<String> =
        backends.entries
            .map { (id, backend) -> id to (runCatching { backend.name }.getOrNull() ?: id) }
            .sortedBy { (_, displayName) -> displayName }
            .map { (id, _) -> id }

    /**
     * The backend the user selected on the Agent settings screen.
     *
     * Published so a backend can find out whether it is the active one without reading this
     * plugin's preferences — see [LlmInferenceService.getPreferredBackendId].
     *
     * Read through the registry rather than from the preference file directly, so "nothing has been
     * chosen" means the same here as it does on the settings screen; resolution turns on that
     * distinction now, and reading the file twice let the two answer differently on a blank value.
     *
     * @return the selected backend id, or null when nothing has been chosen yet
     */
    override fun getPreferredBackendId(): String? = BackendRegistry.selectedId()

    override fun cancelGeneration() {
        currentGeneration?.cancel(true)
        currentGeneration = null

        // One backend refusing to cancel must not leave the others generating.
        backends.values.filterIsInstance<CancellableBackend>().forEach { backend ->
            try {
                backend.cancelStreaming()
            } catch (e: Throwable) {
                logger?.error("A backend failed to cancel its generation", e)
            }
        }
    }
}
