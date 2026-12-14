package org.appdevforall.codeonthego.plugins.aiagentgemini.backend

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.aiagentgemini.R
import org.appdevforall.codeonthego.plugins.aiagentgemini.errors.CredentialFailure
import org.appdevforall.codeonthego.plugins.aiagentgemini.errors.CredentialFailureLog
import org.appdevforall.codeonthego.plugins.aiagentgemini.errors.GeminiErrorFormatter
import org.appdevforall.codeonthego.plugins.aiagentgemini.errors.GeminiFailure
import org.appdevforall.codeonthego.plugins.aiagentgemini.errors.GeminiHttpException
import org.appdevforall.codeonthego.plugins.aiagentgemini.errors.failureKind
import org.appdevforall.codeonthego.plugins.aiagentgemini.errors.isCredentialProblem
import org.appdevforall.codeonthego.plugins.aiagentgemini.logging.LOG_PREFIX
import org.appdevforall.codeonthego.plugins.aiagentgemini.preferences.GeminiPreferences
import org.appdevforall.codeonthego.plugins.aiagentgemini.prompt.GeminiSystemPrompt
import org.appdevforall.codeonthego.plugins.aiagentgemini.prompt.config.GeminiPromptConfig
import org.appdevforall.codeonthego.plugins.aiagentgemini.security.secureApiKeyStore
import org.appdevforall.codeonthego.plugins.security.KeystoreSecretStore
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.*
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tool-protocol tracing, under the tag suffix `ai-core` uses for the other half of the same run:
 * `adb logcat -s AiCore.AgentTrace:V AiAgentGemini.AgentTrace:V` reads a run end to end.
 *
 * These lines go through [Log] rather than `context.logger`, which the host funnels into its own
 * class's tag with only a `[pluginId]` prefix — unfilterable, and why a captured log of an agent
 * run showed nothing from this plugin at all.
 */
private const val TAG = "$LOG_PREFIX.AgentTrace"

/**
 * Gemini API backend for cloud-based LLM inference.
 *
 * Talks to the Generative Language REST API directly over [HttpURLConnection] rather than the
 * google-genai SDK: the SDK bundles OkHttp 4.x and calls `RequestBody.create(String, MediaType)`,
 * but plugins run in the host IDE's classloader where `okhttp3` resolves to the host's older
 * OkHttp (no such overload) — that mismatch crashed generation with a NoSuchMethodError.
 * HttpURLConnection has no third-party dependency, so it works regardless of the host's OkHttp.
 *
 * @param promptConfig the loaded prompt config, or null while it loads; must return without blocking
 */
class GeminiBackend(
    private val context: PluginContext,
    private val promptConfig: () -> GeminiPromptConfig?,
) : HistoryCapableBackend, CancellableBackend, ConfigurableBackend, ToolCallingBackend,
    EmbeddingModelSelectable, WebSearchBackend, ActiveModelReportingBackend,
    ContextWindowReportingBackend {

    private val scope = CoroutineScope(Dispatchers.IO)

    @Volatile
    private var currentJob: Job? = null

    /**
     * Last decryption, as (value on disk -> plaintext). Decrypting costs a Keystore IPC round
     * trip and [isAvailable] runs on every generate, so caching against the raw stored value
     * pays that cost once and re-decrypts only when the stored key actually changes.
     */
    @Volatile
    private var keyCache: Pair<String, String?>? = null

    /**
     * Where a refused credential is left for the settings pane to report, so a key problem is not
     * only readable in a transcript the user has already navigated away from.
     */
    private val credentialFailures = CredentialFailureLog(::agentPrefs)

    /**
     * Vector length the API actually returned, as (embedding model -> dimensions).
     *
     * Reported rather than assumed: `gemini-embedding-001` accepts an output dimensionality and
     * several models share a default width, so a tabulated value could name a size the API is not
     * producing. Keyed by model so switching the setting cannot report the previous model's width.
     */
    @Volatile
    private var observedDimensions: Pair<String, Int>? = null

    companion object {
        /** Current default model. gemini-1.5-* is retired on v1beta and now 404s. */
        const val DEFAULT_MODEL = "gemini-2.5-flash"

        /**
         * Current default embedding model. Separate from [DEFAULT_MODEL] because no model here
         * advertises both `generateContent` and `embedContent`.
         */
        const val DEFAULT_EMBEDDING_MODEL = "gemini-embedding-001"

        /** Base URL for the v1beta models API (ListModels, generateContent, streaming). */
        private const val MODELS_BASE_URL =
            "https://generativelanguage.googleapis.com/v1beta/models"

        /** Generation method for chat; also the flag ListModels advertises for chat-capable models. */
        private const val METHOD_GENERATE_CONTENT = "generateContent"

        /** The flag ListModels advertises for embedding-capable models. */
        private const val METHOD_EMBED_CONTENT = "embedContent"

        /** Batch embedding method, the only one this backend calls to produce vectors. */
        private const val METHOD_BATCH_EMBED_CONTENTS = "batchEmbedContents"

        /** Server-sent-events streaming variant of [METHOD_GENERATE_CONTENT]. */
        private const val METHOD_STREAM_GENERATE_CONTENT = "streamGenerateContent"

        /** `finishReason` for a reply the model's output cap cut short. */
        private const val FINISH_REASON_MAX_TOKENS = "MAX_TOKENS"

        /** `finishReason` for a tool call Gemini could not put into valid form. */
        private const val FINISH_REASON_MALFORMED_FUNCTION_CALL = "MALFORMED_FUNCTION_CALL"

        /** `finishReason` of an ordinary end of reply. */
        private const val FINISH_REASON_STOP = "STOP"

        /** Resends, each with its own nudge, after an empty `STOP` reply before the user sees an error. */
        private val EMPTY_REPLY_AUTO_RETRIES = EmptyReplyNudge.LINES.size
    }

    /** This plugin's own settings, written by its settings pane and read here at request time. */
    private fun agentPrefs(): SharedPreferences? = try {
        GeminiPreferences.of(context)
    } catch (e: Exception) {
        context.logger.error("GeminiBackend: Error getting preferences", e)
        null
    }

    /**
     * Get the model name from preferences, or use the current default.
     */
    private fun getModelName(): String =
        agentPrefs()?.getString(GeminiPreferences.KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL

    /**
     * When the stored key was saved, or 0 when none is stored.
     *
     * Read into a local at the top of each request and carried to that request's error handler: a
     * field on the backend is overwritten by any other key read before the refusal lands.
     */
    private fun storedKeyStamp(): Long =
        agentPrefs()?.getLong(GeminiPreferences.KEY_API_KEY_TIMESTAMP, 0L) ?: 0L

    /**
     * The embedding model this key is configured to use.
     *
     * Read at call time, like the chat model: a consumer holds this backend for the life of the
     * IDE, so a cached value would keep embedding with a model the user has already replaced.
     */
    override fun getEmbeddingModelId(): String =
        agentPrefs()?.getString(GeminiPreferences.KEY_EMBEDDING_MODEL, DEFAULT_EMBEDDING_MODEL)
            ?.trim()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_EMBEDDING_MODEL

    /**
     * The models the saved key can embed with: those that advertise `embedContent`. A saved model
     * the list omits is replaced by its first entry.
     *
     * Fails rather than answering empty without a key, so the screen offering the choice can say
     * why there is no list instead of drawing an empty one.
     *
     * @return the embedding models in catalog order, or a future completed exceptionally with the
     *   sentence a refused chat turn shows, or, with no usable key, why none could be read
     */
    override fun listEmbeddingModels(): CompletableFuture<List<String>> {
        val keyStamp = storedKeyStamp()
        return launchFuture(
            describeFailure = { e ->
                context.logger.warn("GeminiBackend: listing embedding models failed: ${e.message}")
                IOException(formatErrorMessage(e, keyStamp), e)
            },
        ) {
            val apiKey = readGeminiApiKey()
            if (apiKey.isNullOrBlank()) throw ReportedFailure(missingKeyMessage())
            val models = describeCatalog(apiKey).embedding
            // Off a retired saved model, as OpenAI does: the live catalog omitting it means a 404.
            models.firstOrNull()?.takeIf { getEmbeddingModelId() !in models }
                ?.let(::setEmbeddingModelId)
            models
        }
    }

    /**
     * Stores [modelId] where [getEmbeddingModelId] reads it.
     *
     * The plugin watches this key, so writing it is what tells AI Core's listeners; setting the
     * current model again writes nothing and so tells nobody.
     */
    override fun setEmbeddingModelId(modelId: String) {
        val model = modelId.trim()
        require(model.isNotEmpty()) { "The embedding model id must not be empty" }
        if (model == getEmbeddingModelId()) return
        agentPrefs()?.edit()?.putString(GeminiPreferences.KEY_EMBEDDING_MODEL, model)?.apply()
        context.logger.info("GeminiBackend: embedding model set to $model")
    }

    /**
     * Vector length the API last produced for the configured embedding model.
     *
     * @return the width reported by the last successful call, or 0 before there has been one. The
     *   reported value is used rather than the model's documented default precisely because a
     *   model that accepts an output dimensionality can answer with a different one.
     */
    override fun getEmbeddingDimensions(): Int {
        val (model, dimensions) = observedDimensions ?: return 0
        return if (model == getEmbeddingModelId()) dimensions else 0
    }

    /**
     * Embeds [texts] in request order, splitting into as many calls as the API's per-call cap needs.
     *
     * @param texts the batch to embed; an empty list completes with an empty list and no request
     * @return the vectors, one per input and in the same order; completed exceptionally with the
     *   formatted failure when any call fails, so a caller indexing a project can abort rather than
     *   store a partial space
     */
    override fun embed(texts: List<String>): CompletableFuture<List<FloatArray>> {
        if (texts.isEmpty()) return CompletableFuture.completedFuture(emptyList())
        val keyStamp = storedKeyStamp()
        return launchFuture(
            describeFailure = { e ->
                context.logger.error("GeminiBackend: embedding ${texts.size} texts failed", e)
                // The formatted sentence, not the raw body: this message reaches the user through
                // whichever consumer asked, exactly as a refused chat turn's does.
                IOException(formatErrorMessage(e, keyStamp), e)
            },
        ) {
            val apiKey = readGeminiApiKey()
            if (apiKey.isNullOrBlank()) throw ReportedFailure(missingKeyMessage())
            embedBatches(texts, apiKey)
        }
    }

    /**
     * Issues one call per batch and concatenates the answers.
     *
     * Sequential rather than parallel: the calls of one index build share a rate-limit bucket, so
     * firing them at once buys a 429 instead of throughput.
     *
     * @param texts the whole batch, in the caller's order
     * @param apiKey the key to authenticate every call with
     * @return the vectors, in the caller's order
     */
    private suspend fun embedBatches(texts: List<String>, apiKey: String): List<FloatArray> {
        val model = getEmbeddingModelId()
        val vectors = ArrayList<FloatArray>(texts.size)
        for (batch in GeminiEmbeddingProtocol.batches(texts)) {
            coroutineContext.ensureActive()
            val response = requestJson(
                model = model,
                method = METHOD_BATCH_EMBED_CONTENTS,
                apiKey = apiKey,
                body = GeminiEmbeddingProtocol.body(model, batch),
            )
            vectors.addAll(GeminiEmbeddingProtocol.vectors(response, batch.size))
        }
        vectors.firstOrNull()?.let { observedDimensions = model to it.size }
        context.logger.info(
            "GeminiBackend: embedded ${texts.size} texts with $model " +
                "(${vectors.firstOrNull()?.size ?: 0} dimensions)"
        )
        return vectors
    }

    /**
     * Read the saved Gemini API key from AI Core's shared prefs, or null.
     *
     * Decryption is Keystore IPC + AES/GCM and must not run on the main thread. Every caller
     * today reaches this from [Dispatchers.IO], but [LlmBackend.isAvailable] is a synchronous
     * interface method a future caller could invoke from the UI thread — so instead of relying
     * on that, a main-thread call answers from the cache and kicks off a background refresh
     * rather than blocking; [warmKeyCache] fills the cache first so that never reports "no key".
     */
    private fun readGeminiApiKey(): String? {
        val stored = agentPrefs()?.getString(GeminiPreferences.KEY_API_KEY, null)
        if (stored.isNullOrBlank()) {
            keyCache = null
            return null
        }
        keyCache?.let { (raw, plain) -> if (raw == stored) return plain }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            context.logger.warn("GeminiBackend: API key read on the main thread; refreshing off-thread")
            // close() cancels scope, so without this guard the launch is a silent no-op.
            if (scope.isActive) {
                scope.launch { refreshKeyCache() }
            } else {
                context.logger.warn("GeminiBackend: backend already closed; not refreshing key cache")
            }
            return null
        }
        return refreshKeyCache()
    }

    /**
     * Decrypt the stored key — upgrading a pre-encryption plaintext value in passing — and
     * cache the result. Off-main-thread only; see [readGeminiApiKey].
     */
    private fun refreshKeyCache(): String? {
        val prefs = agentPrefs()
        val plain = when (val stored = secureApiKeyStore.readAndMigrate(prefs, GeminiPreferences.KEY_API_KEY)) {
            is KeystoreSecretStore.Stored.Value -> stored.plain.trim().takeIf { it.isNotBlank() }
            KeystoreSecretStore.Stored.Absent -> null
            // Reported here rather than passed on as "no key": generation fails either way, but a
            // lost Keystore entry needs the key entering again, and the log is all that says so.
            KeystoreSecretStore.Stored.Unreadable -> {
                context.logger.warn(
                    "GeminiBackend: the saved API key cannot be decrypted on this device; " +
                        "it has to be entered again in settings"
                )
                null
            }
            // Transient, so it returns without caching: the key is very likely intact, and caching
            // this answer would freeze "no key" until the stored value itself changed.
            KeystoreSecretStore.Stored.Unavailable -> {
                context.logger.warn(
                    "GeminiBackend: the keystore could not be reached to read the saved API key; " +
                        "retrying on the next read"
                )
                return null
            }
        }
        val raw = prefs?.getString(GeminiPreferences.KEY_API_KEY, null)
        keyCache = raw?.let { it to plain }
        return plain
    }

    /**
     * Warm [keyCache] off-thread, so the synchronous [isAvailable] never reports "no key" for a
     * stored, decryptable key just because it was first called from the main thread. Invoked from
     * [GeminiPlugin.activate].
     */
    fun warmKeyCache() {
        if (!scope.isActive) return
        scope.launch {
            try {
                val warmed = refreshKeyCache() != null
                context.logger.debug("GeminiBackend: key cache warmed (key present: $warmed)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                context.logger.warn("GeminiBackend: could not warm key cache: ${e.message}")
            }
        }
    }

    override fun getId(): String = "gemini"

    override fun getName(): String = "Gemini API"

    /**
     * The chat model requests go to, for the Agent's backend tag. Read from preferences like every
     * request, so it is never stale; the plugin reports a change through `notifyBackendChanged`.
     */
    override fun getActiveModelName(): String = getModelName()

    /**
     * The active model's input limit, as the last catalog listed it, or the documented default.
     * Read from preferences, so no request is made; the plugin watches the stored limits.
     */
    override fun getContextWindowTokens(): Int {
        val stored = agentPrefs()?.getString(GeminiPreferences.KEY_MODEL_CONTEXT_WINDOWS, null)
        return GeminiContextWindow.resolve(getModelName(), GeminiContextWindow.decode(stored))
    }

    /**
     * Written for a large cloud model; see [GeminiSystemPrompt] for why the wording belongs here.
     * Null until the config is loaded or when it cannot render, which ai-core
     * answers with its default prompt; never blocks, since the caller's thread is ai-core's.
     */
    override fun getSystemPrompt(request: SystemPromptRequest): String? {
        val config = promptConfig()
        if (config == null) {
            context.logger.warn("GeminiBackend: prompt config not loaded; ai-core default used")
            return null
        }
        return try {
            GeminiSystemPrompt.build(request, config)
        } catch (e: IllegalArgumentException) {
            context.logger.error("GeminiBackend: prompt did not render; ai-core default used", e)
            null
        }
    }

    /** Room to plan, matching the high-autonomy prompt this backend asks for. */
    override fun getDefaultTemperature(): Float = 0.7f

    /**
     * This backend draws its own settings, so the consumer needs no knowledge of API keys, AI
     * Studio or Google's model catalog.
     */
    override fun getSettingsFragmentClassName(): String =
        "org.appdevforall.codeonthego.plugins.aiagentgemini.settings.GeminiSettingsFragment"

    /** Searches through Google Search grounding; see [GeminiWebSearch]. */
    override fun canSearchWeb(): Boolean = true

    override fun isAvailable(): Boolean {
        // Not gated on a recorded refusal: an unavailable backend is never called, so none could clear it.
        val apiKey = readGeminiApiKey()
        context.logger.debug("GeminiBackend.isAvailable() - API key configured: ${!apiKey.isNullOrBlank()}")
        return !apiKey.isNullOrBlank()
    }

    override fun generate(prompt: String, config: LlmConfig): CompletableFuture<LlmResponse> {
        val future = CompletableFuture<LlmResponse>()

        val job = scope.launch {
            val keyStamp = storedKeyStamp()
            try {
                val apiKey = readGeminiApiKey()
                    ?: run {
                        future.complete(LlmResponse.failure(missingKeyMessage(), FailureKind.CONFIGURATION))
                        return@launch
                    }

                val startTime = System.currentTimeMillis()
                context.logger.info("GeminiBackend: Generating response for prompt (${prompt.length} chars)")

                val contents = JSONArray().put(contentJson("user", prompt))
                val body = buildRequestJson(contents, config)
                val text = if (GeminiWebSearch.isRequested(config)) {
                    val response = retryingTransient {
                        requestJson(
                            getModelName(), METHOD_GENERATE_CONTENT, apiKey, GeminiWebSearch.declareSearch(body)
                        )
                    }
                    val resolved = resolveSources(GeminiWebSearch.sourceUris(response))
                    GeminiWebSearch.withSources(extractText(response), response, resolved)
                } else {
                    retryingTransient { requestText(getModelName(), apiKey, body) }
                }

                if (text.isBlank()) {
                    future.complete(LlmResponse.failure(userMessage(GeminiFailure.NoReply(null))))
                } else {
                    val tokenCount = text.split("\\s+".toRegex()).size  // Approximate token count
                    context.logger.info("GeminiBackend: Generated ${text.length} chars, ~$tokenCount tokens")
                    future.complete(LlmResponse.success(text, tokenCount, System.currentTimeMillis() - startTime))
                }
            } catch (e: CancellationException) {
                future.cancel(true)
                throw e
            } catch (e: Exception) {
                context.logger.error("GeminiBackend: Error generating response", e)
                future.complete(failedResponse(classifyFailure(e, keyStamp)))
            }
        }
        currentJob = job
        future.cancelJobOnCancel(job)

        return future
    }

    override fun generateStreaming(
        prompt: String,
        config: LlmConfig,
        callback: StreamCallback
    ) {
        val contents = JSONArray().put(contentJson("user", prompt))
        streamContents(contents, config, emptyList(), callback.asToolCallback())
    }

    /**
     * Builds the `contents[]` array for a multi-turn request.
     *
     * Consecutive same-role turns are merged into one content, because the transcript no longer
     * always alternates: the agent loop drops an ASSISTANT turn that carried only a native call
     * and no prose, leaving the user message and the tool results it produced adjacent.
     *
     * The system prompt is NOT one of these turns: [buildRequestJson] sends it as the request's
     * `systemInstruction`, where the API privileges it over anything a later turn says.
     *
     * @param history the conversation so far, oldest first
     * @param prompt the current user turn, appended last
     */
    internal fun buildContents(
        history: List<ChatMessage>,
        prompt: String
    ): JSONArray {
        val turns = mutableListOf<Pair<String, String>>()
        // Folds a turn into the previous one when the role repeats, so the roles alternate.
        fun add(role: String, text: String) {
            val last = turns.lastOrNull()
            if (last != null && last.first == role) {
                turns[turns.lastIndex] = role to (last.second + "\n\n" + text)
            } else {
                turns.add(role to text)
            }
        }
        for (msg in history) {
            val role = when (msg.role) {
                ChatMessage.Role.USER -> "user"
                ChatMessage.Role.ASSISTANT -> "model"
                // Gemini has no system role; a mid-conversation system note goes as a user turn.
                ChatMessage.Role.SYSTEM -> "user"
                // A functionResponse part pairs with a functionCall one, and the assistant turn
                // in history is text, so a tool result rides in as a user turn instead.
                ChatMessage.Role.TOOL -> "user"
            }
            add(role, msg.content)
        }
        add("user", prompt)

        val contents = JSONArray()
        for ((role, text) in turns) {
            contents.put(contentJson(role, text))
        }
        return contents
    }

    /**
     * Streams one `streamGenerateContent` request over the already-built [contents].
     *
     * @param contents the request's `contents[]` turns
     * @param config sampling settings for this request
     * @param tools the tools to declare, or empty to stream plain text
     * @param callback receives tokens, tool calls, completion, and errors
     */
    private fun streamContents(
        contents: JSONArray,
        config: LlmConfig,
        tools: List<ToolDefinition>,
        callback: ToolStreamCallback
    ) {
        currentJob = scope.launch {
            val keyStamp = storedKeyStamp()
            try {
                val apiKey = readGeminiApiKey()
                    ?: run {
                        callback.onError(missingKeyMessage(), FailureKind.CONFIGURATION)
                        return@launch
                    }

                val startTime = System.currentTimeMillis()
                var empties = 0
                var outcome: StreamOutcome
                while (true) {
                    val body = buildRequestJson(EmptyReplyNudge.nudged(contents, empties), config, tools)
                    // `declared` counts what reached the body, not what was asked for: a schema
                    // [buildRequestJson] had to drop falls back to text calls without saying so here.
                    Log.i(
                        TAG,
                        "REQUEST | model=${getModelName()} turns=${contents.length()} " +
                            "sys=${body.has("systemInstruction")} " +
                            "tools=${tools.size} declared=${declaredToolCount(body)} " +
                            tools.joinToString(",") { it.name }
                    )
                    outcome = retryingTransient { streamOnce(body, apiKey, callback) }
                    if (!outcome.isEmptyStop || empties++ == EMPTY_REPLY_AUTO_RETRIES) break
                }

                val finalText = outcome.text
                val finishReason = outcome.finishReason
                when {
                    // Truncation is why a request to write a whole file came back unusable, and it
                    // reads as an empty reply unless the reason is reported. Only when the cap left
                    // nothing behind: onError deletes the bubble, so reporting it for a long answer
                    // that ran out of room would throw away the prose it did produce.
                    outcome.toolCallCount == 0 && finalText.isBlank() &&
                        finishReason == FINISH_REASON_MAX_TOKENS ->
                        callback.fail(GeminiFailure.ReplyTruncated)

                    outcome.toolCallCount == 0 && finalText.isBlank() ->
                        callback.fail(GeminiFailure.NoReply(finishReason))

                    else -> {
                        // Prose the cap cut off mid-sentence otherwise reads as a finished answer.
                        val cutOff = outcome.toolCallCount == 0 && finishReason == FINISH_REASON_MAX_TOKENS
                        val reply = if (cutOff) {
                            val note = "\n\n" + cutOffNote()
                            callback.onToken(note)
                            finalText + note
                        } else {
                            finalText
                        }
                        val tokenCount = reply.split("\\s+".toRegex()).size
                        // A success: the note says how to get the rest, and the agent loop carries on.
                        callback.onComplete(
                            LlmResponse.success(reply, tokenCount, System.currentTimeMillis() - startTime)
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                Log.e(TAG, "STREAM | failed: ${e.message}", e)
                val failure = classifyFailure(e, keyStamp)
                // Nothing classified it, so its message is ours, not Gemini's; blank shows ai-core's generic line.
                callback.onError(if (failure is GeminiFailure.Failed) "" else userMessage(failure), failure.failureKind)
            }
        }
    }

    /** What one streamed attempt produced; tool calls and any non-blank text already reached the callback. */
    private data class StreamOutcome(
        val text: String,
        val toolCallCount: Int,
        val finishReason: String?,
    ) {
        /** Gemini ended its turn having said nothing, which a resend with a nudge usually fixes. */
        val isEmptyStop: Boolean
            get() = toolCallCount == 0 && text.isBlank() &&
                (finishReason == null || finishReason == FINISH_REASON_STOP)
    }

    /**
     * Streams [body] once, passing tokens and tool calls to [callback] as they arrive.
     *
     * Text is held back while it is still blank, so an attempt that ends as an empty `STOP` and is
     * resent leaves nothing behind in the bubble.
     *
     * @return what the stream produced, for the caller to complete, fail or retry on
     */
    private suspend fun streamOnce(
        body: JSONObject,
        apiKey: String,
        callback: ToolStreamCallback,
    ): StreamOutcome {
        val fullText = StringBuilder()
        var chunkCount = 0
        var toolCallCount = 0
        // Last chunk's reason wins: only the final one carries why generation stopped.
        var finishReason: String? = null
        // Read outside the tagged block: `coroutineContext` is only reachable from suspend code.
        val requestJob = coroutineContext[Job]
        withTrafficTag(NetworkTags.INFERENCE) {
            val conn = openConnection(getModelName(), METHOD_STREAM_GENERATE_CONTENT, sse = true, apiKey = apiKey)
            val cancelHandle = requestJob?.invokeOnCompletion { cause ->
                if (cause != null) conn.disconnect()
            }
            try {
                writeBody(conn, body)
                checkResponse(conn)
                // SSE: each chunk arrives as a `data: {json}` line; parse text as it streams.
                conn.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        requestJob?.ensureActive()
                        if (!line.startsWith("data:")) continue
                        val payload = line.substringAfter("data:").trim()
                        if (payload.isEmpty() || payload == "[DONE]") continue
                        // A malformed/non-JSON chunk must not abort the whole stream; skip it.
                        val chunk = runCatching { GeminiToolProtocol.parseChunk(JSONObject(payload)) }.getOrElse {
                            Log.w(TAG, "CHUNK | skipped malformed SSE chunk: ${it.message}")
                            GeminiToolProtocol.StreamChunk.EMPTY
                        }
                        chunk.finishReason?.let { finishReason = it }
                        if (chunk.text.isNotEmpty()) {
                            chunkCount++
                            val heldBack = fullText.isBlank()
                            fullText.append(chunk.text)
                            when {
                                fullText.isBlank() -> Unit
                                heldBack -> callback.onToken(fullText.toString())
                                else -> callback.onToken(chunk.text)
                            }
                        }
                        for (call in chunk.calls) {
                            toolCallCount++
                            Log.i(
                                TAG,
                                "FUNCTION_CALL | tool=${call.name} " +
                                    "args=${call.args.orEmpty().keys.joinToString(",")}"
                            )
                            callback.onToolCall(call)
                        }
                    }
                }
            } finally {
                cancelHandle?.dispose()
                conn.disconnect()
            }
        }
        Log.i(
            TAG,
            "STREAM | chars=${fullText.length} chunks=$chunkCount calls=$toolCallCount " +
                "finish=$finishReason"
        )
        return StreamOutcome(fullText.toString(), toolCallCount, finishReason)
    }

    override fun generateWithHistory(
        history: List<ChatMessage>,
        prompt: String,
        config: LlmConfig
    ): CompletableFuture<LlmResponse> {
        context.logger.info("GeminiBackend.generateWithHistory() called with ${history.size} messages")

        val future = CompletableFuture<LlmResponse>()

        val job = scope.launch {
            val keyStamp = storedKeyStamp()
            try {
                val apiKey = readGeminiApiKey()
                    ?: run {
                        future.complete(LlmResponse.failure(missingKeyMessage(), FailureKind.CONFIGURATION))
                        return@launch
                    }

                val startTime = System.currentTimeMillis()

                val contents = buildContents(history, prompt)

                val text = retryingTransient { requestText(getModelName(), apiKey, buildRequestJson(contents, config)) }

                if (text.isBlank()) {
                    future.complete(LlmResponse.failure(userMessage(GeminiFailure.NoReply(null))))
                } else {
                    val tokenCount = text.split("\\s+".toRegex()).size
                    context.logger.info("GeminiBackend: Generated ${text.length} chars with history, ~$tokenCount tokens")
                    future.complete(LlmResponse.success(text, tokenCount, System.currentTimeMillis() - startTime))
                }
            } catch (e: CancellationException) {
                future.cancel(true)
                throw e
            } catch (e: Exception) {
                context.logger.error("GeminiBackend: Error generating with history", e)
                future.complete(failedResponse(classifyFailure(e, keyStamp)))
            }
        }
        currentJob = job
        future.cancelJobOnCancel(job)

        return future
    }

    /**
     * List what the saved API key can reach, split by the capability each model declares. The
     * result reflects the live v1beta catalog, so any name returned here is safe to request
     * without a 404 for a retired model.
     *
     * Returns an empty catalog when no key is configured and completes exceptionally on a
     * network/API failure, so the caller can fall back to a current-models-only list and
     * never advertise a dead model.
     */
    internal fun listCatalog(): CompletableFuture<ModelCatalog> =
        // A closed scope fails at once, not after the gateway's blocking 60-second get().
        launchFuture(
            describeFailure = { e ->
                context.logger.error("GeminiBackend: Error in listCatalog", e)
                e
            },
        ) {
            val key = readGeminiApiKey()
            if (key.isNullOrBlank()) {
                context.logger.warn("GeminiBackend: no API key configured; cannot list live models")
                ModelCatalog.EMPTY
            } else {
                describeCatalog(key)
            }
        }

    /**
     * List the models a caller-supplied [apiKey] can use, instead of the one saved on disk.
     *
     * Lets the settings pane check a just-typed key *before* it is persisted; the no-arg
     * [listCatalog] reads the stored key. Nothing here touches the stored key or [keyCache].
     *
     * @param apiKey the candidate key to authenticate the request with; never logged
     * @return the catalog for [apiKey], or a future completed exceptionally with the
     *   `ListModels HTTP <code>` [IOException] from [fetchAvailableModels] — the caller reads the
     *   status code out of that message to tell a refused key from an unreachable network
     */
    internal fun listCatalog(apiKey: String): CompletableFuture<ModelCatalog> {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            // Not CompletableFuture.failedFuture: that is API 31, and the host still runs on 28.
            return CompletableFuture<ModelCatalog>().apply {
                completeExceptionally(IllegalArgumentException("Gemini API key is blank"))
            }
        }
        return launchFuture(
            describeFailure = { e ->
                context.logger.warn("GeminiBackend: candidate key check failed: ${e.message}")
                e
            },
        ) { describeCatalog(key) }
    }

    /**
     * Fetches the catalog for [apiKey] and logs what each picker got.
     *
     * One walk answers both pickers: a second would pay for pagination twice and let the chat and
     * embedding lists describe different snapshots of the same key.
     *
     * @param apiKey the key to authenticate the walk with; never logged
     * @return the models each picker may offer
     */
    private fun describeCatalog(apiKey: String): ModelCatalog {
        val catalog = fetchAvailableModels(apiKey)
        rememberContextWindows(catalog.contextWindows)
        context.logger.info(
            "GeminiBackend: ${catalog.chat.size} models support $METHOD_GENERATE_CONTENT and " +
                "${catalog.embedding.size} support $METHOD_EMBED_CONTENT"
        )
        return catalog
    }

    /**
     * Stores each chat model's limit where [getContextWindowTokens] reads it. Per model, not per
     * key, so a candidate key's listing is as good as the saved one's; writing the same limits
     * again notifies nobody.
     */
    private fun rememberContextWindows(windows: Map<String, Int>) {
        val encoded = GeminiContextWindow.encode(windows) ?: return
        agentPrefs()?.edit()?.putString(GeminiPreferences.KEY_MODEL_CONTEXT_WINDOWS, encoded)?.apply()
    }

    /**
     * Fetch and parse the ListModels catalog, following pagination, splitting it by the methods
     * each model advertises. Runs on the caller's (IO) coroutine, sockets tagged
     * [NetworkTags.CATALOG] across every page. The
     * `ListModels HTTP <code>` message is a cross-plugin contract — keep that shape if you reword.
     */
    private fun fetchAvailableModels(apiKey: String): ModelCatalog {
        val chat = mutableListOf<String>()
        val embedding = mutableListOf<String>()
        val windows = LinkedHashMap<String, Int>()
        withTrafficTag(NetworkTags.CATALOG) {
            var pageToken: String? = null

            do {
                val url = buildString {
                    append(MODELS_BASE_URL)
                    append("?pageSize=1000")
                    pageToken?.let { append("&pageToken=").append(java.net.URLEncoder.encode(it, "UTF-8")) }
                }

                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    // Pass the API key as a header, never in the URL query string: query
                    // strings leak into logs, proxies, and crash reports.
                    setRequestProperty("x-goog-api-key", apiKey)
                }

                val body = try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        throw java.io.IOException("ListModels HTTP $code: $err")
                    }
                    conn.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    conn.disconnect()
                }

                val json = org.json.JSONObject(body)
                val models = json.optJSONArray("models")
                if (models != null) {
                    for (i in 0 until models.length()) {
                        val model = models.getJSONObject(i)
                        val methods = model.optJSONArray("supportedGenerationMethods") ?: continue
                        val name = model.optString("name").removePrefix("models/")
                        if (name.isBlank()) continue
                        val declared = (0 until methods.length()).map { methods.optString(it) }
                        // By declared capability, not by name: the same question the chat picker
                        // asks, asked of the other method, so neither picker guesses.
                        if (declared.contains(METHOD_GENERATE_CONTENT)) {
                            chat.add(name)
                            model.optInt("inputTokenLimit", 0).takeIf { it > 0 }
                                ?.let { windows[name] = it }
                        }
                        if (declared.contains(METHOD_EMBED_CONTENT)) embedding.add(name)
                    }
                }
                pageToken = json.optString("nextPageToken").takeIf { it.isNotBlank() }
            } while (pageToken != null)
        }

        return ModelCatalog(
            chat = chat.distinct(),
            embedding = embedding.distinct(),
            contextWindows = windows,
        )
    }

    /**
     * Streams a reply for a multi-turn conversation, sending [history] as real `contents[]` turns.
     *
     * @param history the conversation so far, oldest first
     * @param prompt the current user turn
     * @param config sampling settings; its system prompt is sent as the request's systemInstruction
     * @param callback receives tokens, completion, and errors
     */
    override fun generateStreamingWithHistory(
        history: List<ChatMessage>,
        prompt: String,
        config: LlmConfig,
        callback: StreamCallback
    ) {
        streamContents(buildContents(history, prompt), config, emptyList(), callback.asToolCallback())
    }

    /**
     * Streams a turn with [tools] declared to the API, reporting each `functionCall` part through
     * [ToolStreamCallback.onToolCall].
     *
     * This is the path the agent takes. Declaring the tools is what stops Gemini writing a call as
     * prose the caller has to parse back: the arguments arrive already structured, so a file whose
     * contents contain quotes or newlines can no longer break the call carrying it (ADFA-5410).
     *
     * @param prompt the current user turn
     * @param history the conversation so far, oldest first
     * @param config sampling settings; its system prompt is sent as the request's systemInstruction
     * @param tools the tools to declare; an empty list streams plain text
     * @param callback receives tokens, tool calls, completion, and errors
     */
    override fun generateStreamingWithTools(
        prompt: String,
        history: List<ChatMessage>,
        config: LlmConfig,
        tools: List<ToolDefinition>,
        callback: ToolStreamCallback
    ) {
        streamContents(buildContents(history, prompt), config, tools, callback)
    }

    /** Cancel any in-flight generation (user pressed Stop). */
    override fun cancelStreaming() {
        currentJob?.cancel()
        currentJob = null
    }

    /**
     * Release all resources: cancel the backend scope and any in-flight
     * request. Called from [GeminiPlugin.dispose].
     *
     * [keyCache] holds the *decrypted* API key, so it is dropped here too — otherwise the
     * plaintext stays reachable on the host process heap for as long as the IDE runs, long
     * after the plugin was unloaded, which is exactly what encrypting at rest is meant to
     * prevent.
     */
    fun close() {
        currentJob?.cancel()
        scope.cancel()
        keyCache = null
    }

    /**
     * POST [body] to a model method and return the concatenated response text.
     *
     * The socket is tagged [NetworkTags.INFERENCE].
     *
     * @param model model name (without the `models/` prefix)
     * @param apiKey Gemini API key
     * @param body request payload built by [buildRequestJson]
     * @return the response text, or "" when the API returned no candidates/parts
     */
    private fun requestText(model: String, apiKey: String, body: JSONObject): String =
        extractText(requestJson(model, METHOD_GENERATE_CONTENT, apiKey, body))

    /**
     * Each source link's real target, resolved in parallel; see [GroundingRedirect].
     *
     * @param uris the links as the grounding metadata gave them.
     * @return each link mapped to its target, which is the link itself when it could not be read.
     */
    private suspend fun resolveSources(uris: List<String>): Map<String, String> = coroutineScope {
        uris.map { uri ->
            async(Dispatchers.IO) {
                uri to withTrafficTag(NetworkTags.SEARCH_SOURCES) { GroundingRedirect.target(uri) }
            }
        }.awaitAll().toMap()
    }

    /**
     * POST [body] to a model method and return the parsed response.
     *
     * The socket is tagged by method: embedding traffic is neither generation nor the catalog, and
     * a shared tag makes `dumpsys netstats` unable to tell an index build from a chat.
     *
     * @param model model name (without the `models/` prefix)
     * @param method the method to call on it, e.g. [METHOD_GENERATE_CONTENT]
     * @param apiKey Gemini API key
     * @param body the request payload
     * @return the parsed response body
     */
    private fun requestJson(
        model: String,
        method: String,
        apiKey: String,
        body: JSONObject,
    ): JSONObject {
        val tag = if (method == METHOD_BATCH_EMBED_CONTENTS) {
            NetworkTags.EMBEDDING
        } else {
            NetworkTags.INFERENCE
        }
        return withTrafficTag(tag) {
            val conn = openConnection(model, method, sse = false, apiKey = apiKey)
            try {
                writeBody(conn, body)
                checkResponse(conn)
                JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * Open a POST connection to `.../models/{model}:{method}`.
     *
     * @param sse when true, requests the server-sent-events stream (`?alt=sse`)
     * @return a configured, not-yet-written [HttpURLConnection]
     */
    private fun openConnection(
        model: String,
        method: String,
        sse: Boolean,
        apiKey: String,
    ): HttpURLConnection {
        val url = buildString {
            append(MODELS_BASE_URL).append('/').append(model).append(':').append(method)
            if (sse) append("?alt=sse")
        }
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000  // generation can run for a while
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            // Header, not query string: keeps the key out of logs, proxies, and crash reports.
            setRequestProperty("x-goog-api-key", apiKey)
        }
    }

    /** Write [body] as the UTF-8 JSON request payload of [conn]. */
    private fun writeBody(conn: HttpURLConnection, body: JSONObject) {
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
    }

    /**
     * Throw a [GeminiHttpException] carrying the API's error body on a non-2xx response, so
     * [formatErrorMessage] can turn it into a user-facing message and [TransientRetry] can read
     * the status and the wait the API asked for.
     */
    private fun checkResponse(conn: HttpURLConnection) {
        val code = conn.responseCode
        if (code !in 200..299) {
            val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val retryAfter = GeminiHttpException.retryDelaySeconds(err)
                ?: TransientRetry.retryAfterSeconds(conn.getHeaderField("retry-after"))
            throw GeminiHttpException(code, err, retryAfter)
        }
        // Every request passes here, streaming or not, and a 2xx is the API accepting the key: any
        // recorded refusal describes a credential that is no longer the one in use. Cleared here
        // rather than on one success path, which left the pane accusing a key it had just proven.
        credentialFailures.clear()
    }

    private suspend fun <T> retryingTransient(request: suspend () -> T): T =
        TransientRetry.run(onRetry = ::announceRetry, attempt = request)

    private fun announceRetry(error: GeminiHttpException, retry: Int, waitMs: Long) {
        context.logger.warn(
            "GeminiBackend: ${error.statusCode} from the API; " +
                "retry $retry of ${TransientRetry.MAX_RETRIES} in ${waitMs}ms"
        )
        val message = context.androidContext.getString(
            if (error.statusCode == 429) R.string.gemini_retry_rate_limited else R.string.gemini_retry_busy,
            waitMs / 1_000,
            retry,
            TransientRetry.MAX_RETRIES,
        )
        val appContext = context.androidContext.applicationContext
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Build a generateContent request body.
     *
     * The system prompt goes in `systemInstruction`, not in `contents`: sent as a user turn it
     * carried no more weight than text the model later read out of a file (ADFA-6223).
     *
     * @param contents the `contents` array of role/parts turns
     * @param config supplies the system prompt, temperature, max output tokens and any tool the
     *   turn must call; see [GeminiToolProtocol.requiredToolConfig]
     * @param tools the tools to declare; omitted from the body when empty
     * @return the request JSON
     */
    internal fun buildRequestJson(
        contents: JSONArray,
        config: LlmConfig,
        tools: List<ToolDefinition> = emptyList(),
    ): JSONObject {
        val body = JSONObject()
            .put("contents", contents)
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", config.temperature.toDouble())
                    .put("maxOutputTokens", config.maxTokens)
            )
        // systemInstruction takes no role; sending one is accepted but says nothing.
        config.systemPrompt?.takeIf { it.isNotBlank() }?.let { systemPrompt ->
            body.put("systemInstruction", partsJson(systemPrompt))
        }
        if (tools.isEmpty()) return body
        // A schema this side cannot express must not cost the user the whole request: dropping the
        // declarations degrades to the text envelope the prompt still describes.
        val declarations = runCatching { GeminiToolProtocol.functionDeclarations(tools) }.getOrElse {
            Log.w(TAG, "REQUEST | could not declare tools, falling back to text calls", it)
            return body
        }
        body.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", declarations)))
        GeminiToolProtocol.requiredToolConfig(config, tools)?.let { body.put("toolConfig", it) }
        return body
    }

    /**
     * How many function declarations [body] ended up carrying.
     *
     * Read back off the body rather than counted from the tool list, so a run whose declarations
     * were dropped is distinguishable in the trace from one that was never offered any tools.
     *
     * @param body a request built by [buildRequestJson]
     * @return the declaration count, or 0 when the body declares no tools
     */
    private fun declaredToolCount(body: JSONObject): Int =
        body.optJSONArray("tools")
            ?.optJSONObject(0)
            ?.optJSONArray("functionDeclarations")
            ?.length()
            ?: 0

    /**
     * Build a single `contents` turn.
     *
     * @param role Gemini role, "user" or "model"
     * @param text the turn's text part
     * @return a `{role, parts:[{text}]}` object
     */
    private fun contentJson(role: String, text: String): JSONObject =
        partsJson(text).put("role", role)

    /**
     * Build a `{parts:[{text}]}` object — a turn without its role, which is what
     * `systemInstruction` takes.
     *
     * @param text the single text part
     * @return the parts object
     */
    private fun partsJson(text: String): JSONObject =
        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))

    /**
     * Adapts a plain stream callback to the tool-aware one [streamContents] takes.
     *
     * @return a [ToolStreamCallback] that forwards every event and reports no tool calls
     */
    private fun StreamCallback.asToolCallback(): ToolStreamCallback = object : ToolStreamCallback {
        override fun onToken(token: String) = this@asToolCallback.onToken(token)
        override fun onToolCall(request: ToolCallRequest) = Unit
        override fun onComplete(response: LlmResponse) = this@asToolCallback.onComplete(response)
        override fun onError(error: String) = this@asToolCallback.onError(error)
        override fun onError(error: String, kind: FailureKind) =
            this@asToolCallback.onError(error, kind)
    }

    /**
     * Extract and concatenate the text parts of the first candidate.
     *
     * @param response a generateContent response (or a single stream chunk)
     * @return the concatenated text, or "" when there are no candidates/parts
     */
    private fun extractText(response: JSONObject): String {
        val candidates = response.optJSONArray("candidates") ?: return ""
        if (candidates.length() == 0) return ""
        val parts = candidates.getJSONObject(0)
            .optJSONObject("content")
            ?.optJSONArray("parts") ?: return ""
        return buildString {
            for (i in 0 until parts.length()) append(parts.getJSONObject(i).optString("text"))
        }
    }

    /**
     * Runs [block] on this backend's scope and completes the returned future with its value.
     *
     * Cancelling the future cancels [block], and a closed backend fails the future at once: after
     * close() cancels the scope, launch is a silent no-op that would leave it pending forever.
     *
     * @param describeFailure turns what [block] threw into what the future fails with; a
     *   [ReportedFailure] skips it, being already in the user's words
     */
    private fun <T> launchFuture(
        describeFailure: (Exception) -> Throwable,
        block: suspend () -> T,
    ): CompletableFuture<T> {
        val future = CompletableFuture<T>()
        if (!scope.isActive) {
            future.completeExceptionally(IllegalStateException("Gemini backend is closed"))
            return future
        }

        val job = scope.launch {
            try {
                future.complete(block())
            } catch (e: CancellationException) {
                future.cancel(true)
                throw e
            } catch (e: ReportedFailure) {
                future.completeExceptionally(e)
            } catch (e: Exception) {
                future.completeExceptionally(describeFailure(e))
            }
        }
        future.cancelJobOnCancel(job)
        return future
    }

    /**
     * Why no key could be used, in words that do not blame a key that was never sent: none saved,
     * one this device can no longer decrypt, or a Keystore that did not answer this time.
     */
    private fun missingKeyMessage(): String {
        val stored = runCatching {
            secureApiKeyStore.readAndMigrate(agentPrefs(), GeminiPreferences.KEY_API_KEY)
        }.getOrNull()
        val res = when (stored) {
            KeystoreSecretStore.Stored.Absent -> R.string.gemini_error_key_missing
            is KeystoreSecretStore.Stored.Value ->
                // Readable now but not a moment ago, or saved blank; only blank lasts.
                if (stored.plain.isBlank()) R.string.gemini_error_key_missing
                else R.string.msg_api_key_unavailable
            KeystoreSecretStore.Stored.Unreadable -> R.string.msg_api_key_unreadable
            KeystoreSecretStore.Stored.Unavailable, null -> R.string.msg_api_key_unavailable
        }
        return try {
            context.androidContext.getString(res)
        } catch (e: Exception) {
            "No usable Gemini API key"
        }
    }

    /**
     * Turn a failure into one user-facing sentence.
     *
     * [GeminiErrorFormatter] decides *what* went wrong; the wording comes from `strings.xml`. The
     * raw HTTP error body stays on the logged exception and must never reach the transcript.
     *
     * @param keyStamp when the key this request read was saved, so a refusal landing after a later
     *   save or clear is not reported against a credential that was never tried
     */
    private fun formatErrorMessage(e: Exception, keyStamp: Long): String =
        userMessage(classifyFailure(e, keyStamp))

    /**
     * What [e] says went wrong, recording a credential refusal for the settings pane.
     *
     * @param keyStamp see [formatErrorMessage]
     */
    private fun classifyFailure(e: Exception, keyStamp: Long): GeminiFailure {
        val failure = GeminiErrorFormatter.classify(e, getModelName())
        // Only a credential failure is recorded: any other reason says nothing about the key, and
        // filing it as one would send the user off to replace a key that works.
        if (failure.isCredentialProblem) credentialFailures.record(failure, keyStamp)
        return failure
    }

    /** [failure] as a failed response: its sentence, and the kind AI Core acts on. */
    private fun failedResponse(failure: GeminiFailure): LlmResponse =
        LlmResponse.failure(userMessage(failure), failure.failureKind)

    /** Reports [failure] on this stream: its sentence, and the kind AI Core acts on. */
    private fun ToolStreamCallback.fail(failure: GeminiFailure) =
        onError(userMessage(failure), failure.failureKind)

    /**
     * Resolve a [GeminiFailure] against the plugin's own resources.
     *
     * `context.androidContext` is plugin-scoped, so this plugin's string ids resolve here. A failed
     * lookup degrades to the generic message rather than throwing out of an error handler.
     */
    private fun userMessage(failure: GeminiFailure): String = try {
        val resources = context.androidContext
        when (failure) {
            is GeminiFailure.ModelUnavailable ->
                resources.getString(R.string.gemini_error_model_unavailable, failure.modelName)

            GeminiFailure.QuotaExceeded ->
                resources.getString(R.string.gemini_error_quota)

            // Through CredentialFailure, which is also what the settings pane resolves, so the
            // transcript and the pane cannot describe the same refusal differently.
            GeminiFailure.KeyRefused ->
                resources.getString(CredentialFailure.KeyRefused.messageRes)

            GeminiFailure.KeyInvalid ->
                resources.getString(CredentialFailure.KeyInvalid.messageRes)

            GeminiFailure.ContextTooLong ->
                resources.getString(R.string.gemini_error_context_too_long)

            is GeminiFailure.RequestRejected -> failure.reason?.let {
                resources.getString(R.string.gemini_error_request_rejected_reason, it)
            } ?: resources.getString(R.string.gemini_error_request_rejected)

            is GeminiFailure.ServiceUnavailable ->
                resources.getString(R.string.gemini_error_service_unavailable, failure.httpStatus)

            is GeminiFailure.Unexpected -> failure.reason?.let {
                resources.getString(R.string.gemini_error_unexpected_reason, failure.httpStatus, it)
            } ?: resources.getString(R.string.gemini_error_unexpected, failure.httpStatus)

            GeminiFailure.Unreachable ->
                resources.getString(R.string.gemini_error_unreachable)

            GeminiFailure.ReplyTruncated ->
                resources.getString(R.string.gemini_error_truncated)

            is GeminiFailure.NoReply -> when (failure.finishReason) {
                FINISH_REASON_MALFORMED_FUNCTION_CALL ->
                    resources.getString(R.string.gemini_error_malformed_call)
                null, FINISH_REASON_STOP -> resources.getString(R.string.gemini_error_empty)
                else -> resources.getString(R.string.gemini_error_empty_reason, failure.finishReason)
            }

            is GeminiFailure.Failed -> failure.reason?.let {
                resources.getString(R.string.gemini_error_failed_reason, it)
            } ?: resources.getString(R.string.gemini_error_failed)
        }
    } catch (e: Exception) {
        context.logger.error("GeminiBackend: could not resolve error string for $failure", e)
        "The Gemini request failed."
    }

    /** The line appended to a reply the output cap cut short, from the plugin's own resources. */
    private fun cutOffNote(): String = try {
        context.androidContext.getString(R.string.gemini_note_reply_cut_off)
    } catch (e: Exception) {
        context.logger.error("GeminiBackend: could not resolve the cut-off note", e)
        "[Reply cut off at the output limit.]"
    }
}

/**
 * A failure already worded for the user, which [GeminiBackend]'s future helper passes on as it is
 * instead of classifying it again as a transport error.
 */
private class ReportedFailure(message: String) : IOException(message)

/**
 * Cancel [job] when this future is cancelled by its caller.
 *
 * [CompletableFuture.cancel] only flips the future's own state, so without this a caller that
 * gives up leaves the HTTP fetch running to completion for a result nobody will read.
 *
 * @param job the coroutine producing this future's value
 */
private fun <T> CompletableFuture<T>.cancelJobOnCancel(job: Job) {
    whenComplete { _, _ -> if (isCancelled) job.cancel() }
}
