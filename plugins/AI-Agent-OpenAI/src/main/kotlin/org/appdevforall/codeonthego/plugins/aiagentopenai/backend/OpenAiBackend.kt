package org.appdevforall.codeonthego.plugins.aiagentopenai.backend

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.ai.LlmBackendRegistration
import org.appdevforall.codeonthego.plugins.aiagentopenai.R
import org.appdevforall.codeonthego.plugins.aiagentopenai.errors.CredentialFailure
import org.appdevforall.codeonthego.plugins.aiagentopenai.errors.CredentialFailureLog
import org.appdevforall.codeonthego.plugins.aiagentopenai.errors.OpenAiErrorFormatter
import org.appdevforall.codeonthego.plugins.aiagentopenai.errors.OpenAiFailure
import org.appdevforall.codeonthego.plugins.aiagentopenai.errors.OpenAiFailureMessages
import org.appdevforall.codeonthego.plugins.aiagentopenai.errors.OpenAiHttpException
import org.appdevforall.codeonthego.plugins.aiagentopenai.errors.failureKind
import org.appdevforall.codeonthego.plugins.aiagentopenai.errors.isCredentialProblem
import org.appdevforall.codeonthego.plugins.aiagentopenai.logging.LOG_PREFIX
import org.appdevforall.codeonthego.plugins.aiagentopenai.preferences.OpenAiPreferences
import org.appdevforall.codeonthego.plugins.aiagentopenai.prompt.OpenAiSystemPrompt
import org.appdevforall.codeonthego.plugins.aiagentopenai.prompt.config.OpenAiPromptConfig
import org.appdevforall.codeonthego.plugins.aiagentopenai.security.ApiKeyCache
import org.appdevforall.codeonthego.plugins.aiagentopenai.settings.BaseUrlPolicy
import org.appdevforall.codeonthego.plugins.aiagentopenai.settings.BaseUrlResult
import org.appdevforall.codeonthego.plugins.aiagentopenai.settings.ContextWindowSetting
import org.appdevforall.codeonthego.plugins.aiagentopenai.settings.ServerPresets
import org.appdevforall.codeonthego.plugins.services.CapabilityStatus
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.*
import org.appdevforall.codeonthego.plugins.services.SharedServices
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Tool-protocol tracing, under the tag suffix `ai-core` uses for the other half of the same run:
 * `adb logcat -s AiCore.AgentTrace:V AiAgentOpenAi.AgentTrace:V` reads a run end to end.
 *
 * Through [Log] rather than `context.logger`, which the host funnels into its own class's tag with
 * only a `[pluginId]` prefix — unfilterable, and so absent from a captured log of an agent run.
 */
private const val TAG = "$LOG_PREFIX.AgentTrace"

/** How much of a refusal's body the trace keeps: enough for the field and the reason it names. */
private const val REFUSAL_BODY_PREVIEW_CHARS = 500

/** One model on one server, the unit a tool refusal is remembered for. */
private data class ServerModel(val baseUrl: String, val model: String)

/**
 * OpenAI-compatible backend: one transport for every server that speaks `chat/completions`.
 *
 * The base URL is a setting, defaulting to OpenAI's own API. Across OpenAI, Ollama, LM Studio,
 * OpenRouter and llama-server the auth header, request JSON, SSE framing and error shape are
 * identical — only the host changes — so this is one backend rather than one per provider.
 *
 * What this class owns is the *conversation*: which model, which turns, what to do when a server
 * rejects a parameter or answers nothing. Sockets are [OpenAiHttpClient]'s, the decrypted key is
 * [ApiKeyCache]'s, and the wording of a failure is [OpenAiFailureMessages]'.
 *
 * @param promptConfig the loaded prompt config, or null while it loads; must return without blocking
 * @param onStatusChanged told when [getStatus] changes, to report it through `notifyBackendChanged`;
 *   a change of [getContextWindowTokens] is announced by the settings it is read from instead.
 */
class OpenAiBackend(
    private val context: PluginContext,
    private val promptConfig: () -> OpenAiPromptConfig?,
    onStatusChanged: () -> Unit = {},
) : HistoryCapableBackend, CancellableBackend, ConfigurableBackend, ToolCallingBackend,
    EmbeddingModelSelectable, WebSearchBackend, StatusReportingBackend,
    ActiveModelReportingBackend, ContextWindowReportingBackend {

    private val scope = CoroutineScope(Dispatchers.IO)

    /** The assistant turns this backend's calls came from; see [CallLedger]. */
    private val ledger = CallLedger()

    private val http = OpenAiHttpClient()

    /** For [checkServer]: a server that is up answers `/models` at once, so it waits far less. */
    private val probeHttp = OpenAiHttpClient(connectTimeoutMs = PROBE_TIMEOUT_MS)

    private val health = ServerHealth(onStatusChanged)

    @Volatile
    private var probeJob: Job? = null

    /** Restarts [checkServer] when the user selects this backend again, if its last check failed. */
    private val selectionWatch = BackendChangeListener { id ->
        val reading = health.readingFor(getBaseUrl())
        if (id == BACKEND_ID && probeJob?.isActive != true &&
            reading.status != CapabilityStatus.AVAILABLE && reading.problem != ServerProblem.KEY_REFUSED
        ) checkServer()
    }

    private val keyCache =
        ApiKeyCache(::openAiPrefs, OpenAiPreferences.KEY_API_KEY, context.logger, scope)

    private val failureMessages = OpenAiFailureMessages(context, ::getBaseUrl)

    /**
     * Where a refused credential is left for the settings pane to report, so a key problem is not
     * only readable in a transcript the user has already navigated away from.
     */
    private val credentialFailures = CredentialFailureLog(::openAiPrefs)

    /** What the configured server's model listing said each model's context window is. */
    private val listedWindows = ListedContextWindows(::openAiPrefs)

    @Volatile
    private var currentJob: Job? = null

    /**
     * Every server and model that answered a tool declaration with a refusal, so a later turn does
     * not pay the same round trip. Keyed by both: one model refusing tools says nothing of the next.
     */
    private val toolsRejectedBy: MutableSet<ServerModel> = ConcurrentHashMap.newKeySet()

    /**
     * Vector length this server actually returned, as (embedding model -> dimensions).
     *
     * Observed rather than tabulated: a compatible server can serve any model under any name, and
     * `text-embedding-3-small` and `text-embedding-ada-002` are both 1536-d, so a hardcoded table
     * would be both incomplete and unable to tell those two apart. Keyed by model so switching the
     * setting cannot report the previous model's width.
     */
    @Volatile
    private var observedDimensions: Pair<String, Int>? = null

    companion object {
        /** Backend id, as persisted by AI Core when the user selects this backend. */
        const val BACKEND_ID = "openai"

        /** Default model, matching the default base URL. Editable on this backend's settings pane. */
        const val DEFAULT_MODEL = "gpt-5"

        /**
         * Default embedding model. Separate from [DEFAULT_MODEL] because the two pickers offer
         * disjoint halves of the same catalog — see [ModelCatalogFilter].
         */
        const val DEFAULT_EMBEDDING_MODEL = "text-embedding-3-small"

        /** Chat endpoint, appended to the configured base URL. */
        private const val CHAT_COMPLETIONS_PATH = "/chat/completions"

        /** Embeddings endpoint, appended to the configured base URL. */
        private const val EMBEDDINGS_PATH = "/embeddings"

        /** Model-catalog endpoint. Optional: many compatible servers do not implement it. */
        private const val MODELS_PATH = "/models"

        private const val PROBE_TIMEOUT_MS = 5_000

        /** How often an unreachable server is checked again, so starting it turns the tag green. */
        private const val RECHECK_INTERVAL_MS = 30_000L
    }

    /** This plugin's own settings, written by its settings pane and read here at request time. */
    private fun openAiPrefs(): SharedPreferences? = try {
        OpenAiPreferences.of(context)
    } catch (e: Exception) {
        context.logger.error("OpenAiBackend: Error getting preferences", e)
        null
    }

    /**
     * The configured server, normalized, falling back to OpenAI's own API.
     *
     * Re-normalized on read rather than trusted: a value written by an older build has not been
     * through the policy.
     */
    private fun getBaseUrl(): String {
        val stored = openAiPrefs()?.getString(OpenAiPreferences.KEY_BASE_URL, null)
        val accepted = BaseUrlPolicy.normalize(stored) as? BaseUrlResult.Accepted
        return accepted?.url ?: BaseUrlPolicy.DEFAULT_BASE_URL
    }

    /** The model to request, or the default when nothing is stored. */
    private fun getModelName(): String =
        openAiPrefs()?.getString(OpenAiPreferences.KEY_MODEL, DEFAULT_MODEL)
            ?.trim()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_MODEL

    /**
     * The embedding model this server is configured to use.
     *
     * Read at call time, like the chat model: a consumer holds this backend for the life of the
     * IDE, so a cached value would keep embedding with a model the user has already replaced.
     */
    override fun getEmbeddingModelId(): String =
        openAiPrefs()?.getString(OpenAiPreferences.KEY_EMBEDDING_MODEL, DEFAULT_EMBEDDING_MODEL)
            ?.trim()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_EMBEDDING_MODEL

    /**
     * The models the configured server offers for embedding, as the settings catalog splits them.
     *
     * The key is read inside the launched work rather than on the caller's thread: decrypting it
     * is a Keystore round trip, and the screen offering the choice calls this from the UI thread.
     *
     * @return the embedding models, or a future completed exceptionally with the same formatted
     *   sentence a refused chat turn shows — a missing key on OpenAI's own API answers 401
     */
    override fun listEmbeddingModels(): CompletableFuture<List<String>> {
        val keyStamp = storedKeyStamp()
        return launchFuture(
            describeFailure = { e ->
                context.logger.warn("OpenAiBackend: listing embedding models failed: ${e.message}")
                IOException(formatErrorMessage(e, keyStamp), e)
            },
        ) { fetchAvailableModels(readApiKeyOrBlank(), getBaseUrl()).embedding }
    }

    /**
     * Stores [modelId] stamped with its server ([OpenAiPreferences.KEY_EMBEDDING_MODEL_URL]). The
     * plugin watches the key, so the write is what tells AI Core's listeners; the current model set
     * again writes only when it was stamped for another server.
     */
    override fun setEmbeddingModelId(modelId: String) {
        val model = modelId.trim()
        require(model.isNotEmpty()) { "The embedding model id must not be empty" }
        val baseUrl = getBaseUrl()
        val stampedFor = openAiPrefs()?.getString(OpenAiPreferences.KEY_EMBEDDING_MODEL_URL, null)
        if (model == getEmbeddingModelId() && stampedFor == baseUrl) return
        openAiPrefs()?.edit()
            ?.putString(OpenAiPreferences.KEY_EMBEDDING_MODEL, model)
            ?.putString(OpenAiPreferences.KEY_EMBEDDING_MODEL_URL, baseUrl)
            ?.apply()
        context.logger.info("OpenAiBackend: embedding model set to $model")
    }

    /**
     * Vector length this server last produced for the configured embedding model.
     *
     * @return the observed width, or 0 before the first successful response — the honest answer,
     *   since only the server knows what a given id produces. Consumers that record provenance
     *   should take the width from the vectors themselves.
     */
    override fun getEmbeddingDimensions(): Int {
        val (model, dimensions) = observedDimensions ?: return 0
        return if (model == getEmbeddingModelId()) dimensions else 0
    }

    /**
     * Embeds [texts] in request order, splitting into as many requests as the API's limits need.
     *
     * @param texts the batch to embed; an empty list completes with an empty list and no request
     * @return the vectors, one per input and in the same order; completed exceptionally with the
     *   formatted failure when any request fails, so a caller indexing a project can abort rather
     *   than store a partial space
     */
    override fun embed(texts: List<String>): CompletableFuture<List<FloatArray>> {
        if (texts.isEmpty()) return CompletableFuture.completedFuture(emptyList())
        val keyStamp = storedKeyStamp()
        return launchFuture(
            describeFailure = { e ->
                context.logger.error("OpenAiBackend: embedding ${texts.size} texts failed", e)
                // The formatted sentence, not the raw body: this message reaches the user through
                // whichever consumer asked, exactly as a refused chat turn's does.
                IOException(formatErrorMessage(e, keyStamp), e)
            },
        ) { embedBatches(texts) }
    }

    /**
     * Issues one request per batch and concatenates the answers.
     *
     * Sequential rather than parallel: the batches of one index build are the same rate-limit
     * bucket, so firing them at once buys a 429 instead of throughput.
     *
     * @param texts the whole batch, in the caller's order
     * @return the vectors, in the caller's order
     */
    private suspend fun embedBatches(texts: List<String>): List<FloatArray> {
        val model = getEmbeddingModelId()
        val vectors = ArrayList<FloatArray>(texts.size)
        for (batch in OpenAiEmbeddingProtocol.batches(texts)) {
            coroutineContext.ensureActive()
            val response = http.post(
                url = getBaseUrl() + EMBEDDINGS_PATH,
                // Blank is legitimate, unlike Gemini: a local server takes no key, as chat too.
                apiKey = readApiKeyOrBlank(),
                body = OpenAiEmbeddingProtocol.body(model, batch),
                tag = NetworkTags.EMBEDDING,
            ) { reader -> JSONObject(reader.readText()) }
            vectors.addAll(OpenAiEmbeddingProtocol.vectors(response, batch.size))
        }
        vectors.firstOrNull()?.let { observedDimensions = model to it.size }
        context.logger.info(
            "OpenAiBackend: embedded ${texts.size} texts with $model " +
                "(${vectors.firstOrNull()?.size ?: 0} dimensions)"
        )
        return vectors
    }

    /**
     * Decrypt the stored key off-thread now, so a main-thread [isAvailable] can't report "no key"
     * for a key that is there. Called once, on activation.
     */
    fun warmKeyCache() = keyCache.warm()

    override fun getId(): String = BACKEND_ID

    /** Falls back to a literal: an empty name would be an unlabelled row in the selector. */
    override fun getName(): String = configLabel(R.string.openai_backend_name, fallback = "OpenAI")

    /**
     * The chat model requests go to, with the server it runs on when that is not OpenAI's own. AI
     * Core puts this after [getName] with its own separator, so the server is bracketed, not dotted.
     */
    override fun getActiveModelName(): String {
        val model = getModelName()
        val server = serverLabel() ?: return model
        return configLabel(R.string.openai_model_on_server, args = arrayOf(model, server))
            .ifEmpty { model }
    }

    /**
     * The window of the model requests go to; see [ContextWindow.resolve] for the order of sources.
     * Reads settings already in memory, never the server.
     */
    override fun getContextWindowTokens(): Int {
        val baseUrl = getBaseUrl()
        val model = getModelName()
        return ContextWindow.resolve(
            userTokens = userContextWindow(baseUrl),
            listedTokens = listedWindows.windowFor(baseUrl, model),
            baseUrl = baseUrl,
            model = model,
        )
    }

    /** The window the user entered for [baseUrl], or null when it is blank or was for another server. */
    private fun userContextWindow(baseUrl: String): Int? {
        val prefs = openAiPrefs() ?: return null
        if (prefs.getString(OpenAiPreferences.KEY_CONTEXT_WINDOW_URL, null) != baseUrl) return null
        val stored = prefs.getInt(OpenAiPreferences.KEY_CONTEXT_WINDOW, 0)
        return ContextWindowSetting.storedOrNull(stored)
    }

    /**
     * Which server the tag should name beside the model: the preset's name, or the host of a URL
     * no preset offers. Null for OpenAI's own API, which [getName] already names.
     */
    private fun serverLabel(): String? {
        val baseUrl = getBaseUrl()
        if (baseUrl == BaseUrlPolicy.DEFAULT_BASE_URL) return null
        val preset = ServerPresets.presetFor(baseUrl) ?: return BaseUrlPolicy.authorityOf(baseUrl)
        return configLabel(preset.labelRes).takeIf { it.isNotEmpty() }
    }

    /** Whether the configured server answered its last check; see [checkServer]. */
    override fun getStatus(): CapabilityStatus = health.readingFor(getBaseUrl()).status

    /** Called across the plugin boundary, so a failed lookup is no reason rather than a throw. */
    override fun getStatusMessage(): String? {
        val reading = health.readingFor(getBaseUrl())
        val problem = reading.problem ?: return null
        return try {
            val res = context.androidContext
            when (problem) {
                ServerProblem.UNREACHABLE ->
                    res.getString(R.string.openai_error_server_not_running, reading.baseUrl)
                ServerProblem.KEY_REFUSED -> res.getString(CredentialFailure.KeyRefused.messageRes)
                ServerProblem.SERVER_ERROR ->
                    res.getString(R.string.openai_error_service_unavailable, reading.httpStatus ?: 0)
            }
        } catch (e: Exception) {
            context.logger.error("OpenAiBackend: could not resolve the status message", e)
            null
        }
    }

    /**
     * Asks the configured server for `/models`, off-thread, and records whether it answered.
     * While it stays unreachable or failing and this backend stays selected, it is asked again every
     * [RECHECK_INTERVAL_MS]; a refused key is not, since only the user can fix it. Replaces a check
     * already running.
     */
    fun checkServer() {
        if (!scope.isActive) return
        // Here rather than once: AI Core calls back through onRegistered after each of its restarts.
        inferenceService()?.addBackendChangeListener(selectionWatch)
        probeJob?.cancel()
        probeJob = scope.launch {
            while (isActive) {
                // Not set up is reported as such by isAvailable; asking OpenAI with no key is noise.
                if (!isAvailable() || !isSelected()) return@launch
                val reading = probe(getBaseUrl())
                // The probe blocks on a socket, so close() may have landed while it waited.
                if (!isActive) return@launch
                health.record(reading)
                val retry = reading.problem == ServerProblem.UNREACHABLE ||
                    reading.problem == ServerProblem.SERVER_ERROR
                if (!retry) return@launch
                delay(RECHECK_INTERVAL_MS)
            }
        }
    }

    /** Whether AI Core routes to this backend; with nothing selected yet it may, so that counts. */
    private fun isSelected(): Boolean =
        inferenceService()?.preferredBackendId.let { it == null || it == BACKEND_ID }

    private fun inferenceService(): LlmInferenceService? = runCatching {
        SharedServices.get(LlmInferenceService::class.java) ?: context.getPluginService(
            LlmBackendRegistration.AI_CORE_PLUGIN_ID, LlmInferenceService::class.java,
        )
    }.getOrNull()

    private fun probe(baseUrl: String): HealthReading = try {
        val body = probeHttp.get(baseUrl + MODELS_PATH, readApiKeyOrBlank())
        // The listing is already here, so the windows it reports cost no request of their own.
        runCatching { ModelCatalog.parse(body) }.getOrNull()?.let { recordWindows(baseUrl, it) }
        HealthReading.available(baseUrl)
    } catch (e: OpenAiHttpException) {
        HealthReading.ofHttpStatus(baseUrl, e.statusCode)
    } catch (e: IOException) {
        context.logger.debug("OpenAiBackend: $baseUrl did not answer: ${e.message}")
        HealthReading.unreachable(baseUrl)
    }

    /**
     * Resolves a label against this plugin's own resources, degrading rather than throwing —
     * [getName] is called across the plugin boundary.
     *
     * @param fallback returned when the lookup fails
     * @param args the format arguments, for a resource that takes any
     */
    private fun configLabel(
        resId: Int,
        fallback: String = "",
        args: Array<Any> = emptyArray(),
    ): String = try {
        context.androidContext.getString(resId, *args)
    } catch (e: Exception) {
        context.logger.error("OpenAiBackend: could not resolve label $resId", e)
        fallback
    }

    /**
     * Written for a large cloud model; see [OpenAiSystemPrompt] for why the wording belongs here.
     * Null until the templates are loaded, which ai-core answers with its default prompt; never
     * blocks, since the caller's thread is ai-core's to choose.
     */
    override fun getSystemPrompt(request: SystemPromptRequest): String? {
        val config = promptConfig()
        if (config == null) {
            context.logger.warn("OpenAiBackend: prompt config not loaded; ai-core default used")
            return null
        }
        return try {
            OpenAiSystemPrompt.build(request, config)
        } catch (e: IllegalArgumentException) {
            context.logger.error("OpenAiBackend: prompt did not render; ai-core default used", e)
            null
        }
    }

    /**
     * Room to plan, matching the high-autonomy prompt this backend asks for — or null for a
     * reasoning model, several of which reject `temperature` outright.
     */
    override fun getDefaultTemperature(): Float? =
        if (RequestTuning.isReasoningModel(getModelName())) null else 0.7f

    /**
     * This backend draws its own settings, so the consumer needs no knowledge of API keys, base
     * URLs or server presets.
     */
    override fun getSettingsFragmentClassName(): String =
        "org.appdevforall.codeonthego.plugins.aiagentopenai.settings.OpenAiSettingsFragment"

    /** Only OpenAI's own Responses API searches; a compatible server refuses the request. */
    override fun canSearchWeb(): Boolean = BaseUrlPolicy.isOpenAiApi(getBaseUrl())

    /**
     * Available when the server can plausibly be called.
     *
     * A key is required only for OpenAI's own API. For any other base URL a non-blank URL is
     * enough: local Ollama and LM Studio need no credential, and demanding one would leave this
     * backend permanently "not available" for the users who asked for a custom server.
     */
    override fun isAvailable(): Boolean {
        val baseUrl = getBaseUrl()
        if (!BaseUrlPolicy.requiresApiKey(baseUrl)) {
            context.logger.debug("OpenAiBackend.isAvailable() - custom server configured: $baseUrl")
            return true
        }
        // Origin-checked, or the backend would report itself ready on a key it will not send.
        val apiKey = readApiKeyOrBlank()
        context.logger.debug("OpenAiBackend.isAvailable() - API key configured: ${apiKey.isNotBlank()}")
        return apiKey.isNotBlank()
    }

    override fun generate(prompt: String, config: LlmConfig): CompletableFuture<LlmResponse> {
        val future = CompletableFuture<LlmResponse>()

        val job = scope.launch {
            val keyStamp = storedKeyStamp()
            try {
                val startTime = System.currentTimeMillis()
                context.logger.info("OpenAiBackend: Generating response for prompt (${prompt.length} chars)")

                val text = if (OpenAiWebSearch.isRequested(config)) {
                    if (!BaseUrlPolicy.isOpenAiApi(getBaseUrl())) {
                        future.complete(LlmResponse.failure(webSearchUnsupported(), FailureKind.OTHER))
                        return@launch
                    }
                    requestWebSearch(prompt, config)
                } else {
                    requestText(OpenAiRequestBuilder.messages(emptyList(), prompt, config.systemPrompt), config)
                }

                if (text.isBlank()) {
                    future.complete(failureResponse(OpenAiFailure.Failed(null)))
                } else {
                    val tokenCount = text.split("\\s+".toRegex()).size  // Approximate token count
                    context.logger.info("OpenAiBackend: Generated ${text.length} chars, ~$tokenCount tokens")
                    future.complete(LlmResponse.success(text, tokenCount, System.currentTimeMillis() - startTime))
                }
            } catch (e: CancellationException) {
                future.cancel(true)
                throw e
            } catch (e: Exception) {
                context.logger.error("OpenAiBackend: Error generating response", e)
                future.complete(failureResponse(classifyFailure(e, keyStamp)))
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
        streamMessages(
            OpenAiRequestBuilder.messages(emptyList(), prompt, config.systemPrompt),
            config,
            emptyList(),
            callback.asToolCallback()
        )
    }

    override fun generateWithHistory(
        history: List<ChatMessage>,
        prompt: String,
        config: LlmConfig
    ): CompletableFuture<LlmResponse> {
        context.logger.info("OpenAiBackend.generateWithHistory() called with ${history.size} messages")

        val future = CompletableFuture<LlmResponse>()

        val job = scope.launch {
            val keyStamp = storedKeyStamp()
            try {
                val startTime = System.currentTimeMillis()

                val messages = OpenAiRequestBuilder.messages(history, prompt, config.systemPrompt)
                val text = requestText(messages, config)

                if (text.isBlank()) {
                    future.complete(failureResponse(OpenAiFailure.Failed(null)))
                } else {
                    val tokenCount = text.split("\\s+".toRegex()).size
                    context.logger.info("OpenAiBackend: Generated ${text.length} chars with history, ~$tokenCount tokens")
                    future.complete(LlmResponse.success(text, tokenCount, System.currentTimeMillis() - startTime))
                }
            } catch (e: CancellationException) {
                future.cancel(true)
                throw e
            } catch (e: Exception) {
                context.logger.error("OpenAiBackend: Error generating with history", e)
                future.complete(failureResponse(classifyFailure(e, keyStamp)))
            }
        }
        currentJob = job
        future.cancelJobOnCancel(job)

        return future
    }

    /**
     * Streams a reply for a multi-turn conversation, sending [history] as real `messages[]` turns.
     *
     * @param history the conversation so far, oldest first
     * @param prompt the current user turn
     * @param config sampling settings; its system prompt becomes the leading `system` turn
     * @param callback receives tokens, completion, and errors
     */
    override fun generateStreamingWithHistory(
        history: List<ChatMessage>,
        prompt: String,
        config: LlmConfig,
        callback: StreamCallback
    ) {
        streamMessages(
            OpenAiRequestBuilder.messages(history, prompt, config.systemPrompt),
            config,
            emptyList(),
            callback.asToolCallback()
        )
    }

    /**
     * Streams a turn with [tools] declared to the server, reporting each `tool_calls` entry through
     * [ToolStreamCallback.onToolCall].
     *
     * This is the path the agent takes. Declaring the tools is what stops the model writing a call
     * as prose the caller has to parse back: the arguments arrive already structured, so a file
     * whose contents contain quotes or newlines can no longer break the call carrying it
     * (ADFA-5410).
     *
     * @param prompt the current user turn
     * @param history the conversation so far, oldest first
     * @param config sampling settings; its system prompt becomes the leading `system` turn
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
        // Only a request that declares tools may carry tool_calls and tool messages.
        val paired = OpenAiRequestBuilder.paired(history, prompt, config.systemPrompt, ledger::turn.takeIf { tools.isNotEmpty() })
        if (paired.nativeHits + paired.nativeMisses > 0) {
            // Roles only: never a key, never content.
            Log.i(
                TAG,
                "NATIVE_HISTORY | ${if (paired.nativeHits > 0) "hit" else "miss"} " +
                    "paired=${paired.nativeHits} text=${paired.nativeMisses} " + OpenAiRequestBuilder.shape(paired.messages)
            )
        }
        // A server found to refuse tools is retried with none, so it needs the text form too.
        val text = if (paired.nativeHits > 0) OpenAiRequestBuilder.messages(history, prompt, config.systemPrompt) else paired.messages
        streamMessages(paired.messages, config, tools, callback, text)
    }

    /**
     * Adapts a plain stream callback to the tool-aware one [streamMessages] takes.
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
     * Streams one `chat/completions` request over the already-built [messages].
     *
     * @param messages the request's `messages[]` turns
     * @param config sampling settings for this request
     * @param tools the tools to declare, or empty to stream plain text
     * @param callback receives tokens, tool calls, completion, and errors
     * @param textMessages [messages] with every tool result as text, sent when no tools are declared
     */
    private fun streamMessages(
        messages: JSONArray,
        config: LlmConfig,
        tools: List<ToolDefinition>,
        callback: ToolStreamCallback,
        textMessages: JSONArray = messages,
    ) {
        currentJob = scope.launch {
            val keyStamp = storedKeyStamp()
            try {
                val startTime = System.currentTimeMillis()

                val fullText = StringBuilder()
                var chunkCount = 0
                var outcome = StreamOutcome()
                var calls = emptyList<ToolCallRequest>()
                withToolRetry(tools) { declared ->
                    // The retry exists because reasoning models and third-party servers disagree
                    // about max_tokens/temperature; see RequestTuning.
                    withParameterRetry(config) { tuning ->
                        fullText.clear()
                        chunkCount = 0
                        val accumulator = OpenAiToolProtocol.CallAccumulator()
                        val sent = if (declared.isEmpty()) textMessages else messages
                        val body = OpenAiRequestBuilder.body(
                            sent,
                            getModelName(),
                            stream = true,
                            config = config,
                            tuning = tuning,
                            tools = declared,
                        )
                        Log.i(
                            TAG,
                            "REQUEST | model=${getModelName()} turns=${sent.length()} " +
                                "tools=${declared.size} " +
                                declared.joinToString(",") { it.name }
                        )
                        outcome = streamOnce(body, accumulator) { chunk ->
                            chunkCount++
                            fullText.append(chunk)
                            callback.onToken(chunk)
                        }
                        calls = accumulator.requests()
                        outcome.droppedCalls = accumulator.droppedCalls
                        // Kept before the calls are reported, so their results can pair with it.
                        if (declared.isNotEmpty()) accumulator.savedTurn(fullText.toString(), calls)?.let(ledger::record)
                    }
                }

                val finalText = fullText.toString()
                Log.i(
                    TAG,
                    "STREAM | chars=${finalText.length} chunks=$chunkCount calls=${calls.size} " +
                        "dropped=${outcome.droppedCalls} finish=${outcome.finishReason}"
                )
                // Reported after the stream, so a call the retry replaced never reaches the caller.
                for (call in calls) {
                    Log.i(
                        TAG,
                        "FUNCTION_CALL | tool=${call.name} " +
                            "args=${call.args.orEmpty().keys.joinToString(",")}"
                    )
                    callback.onToolCall(call)
                }

                // A turn that called a tool and said nothing is the normal agent turn, so only a
                // reply with neither text nor a call is empty.
                if (calls.isEmpty() && finalText.isBlank()) {
                    // The request succeeded and the stream ended, so this is not a failed request;
                    // say which of the empty-reply cases it was instead of a generic error.
                    context.logger.warn(
                        "OpenAiBackend: stream produced no reply text " +
                            "(skipped=${outcome.skippedChunks}, " +
                            "reasoningChars=${outcome.reasoningChars}, " +
                            "droppedCalls=${outcome.droppedCalls}, " +
                            "finishReason=${outcome.finishReason})"
                    )
                    callback.fail(emptyReplyFailure(outcome))
                } else {
                    val tokenCount = finalText.split("\\s+".toRegex()).size
                    context.logger.info("OpenAiBackend: Streamed ${finalText.length} chars in $chunkCount chunks, ~$tokenCount tokens")
                    callback.onComplete(LlmResponse.success(finalText, tokenCount, System.currentTimeMillis() - startTime))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                Log.e(TAG, "STREAM | failed: ${e.message}", e)
                context.logger.error("OpenAiBackend: Error in streaming", e)
                callback.fail(classifyFailure(e, keyStamp))
            }
        }
    }

    /**
     * What one streaming attempt observed beyond the reply text itself.
     *
     * Collected so a stream that ends with no content can say *why* — the difference between a
     * reasoning model that never answered, a server that reported an error inside a 200, and a
     * shape this parser does not understand.
     *
     * @param skippedChunks payloads the parser could not use
     * @param reasoningChars thinking text seen, which is never part of the reply
     * @param finishReason the last `finish_reason` the server sent, if any
     * @param droppedCalls tool calls whose arguments never parsed, i.e. arrived half-written
     */
    private data class StreamOutcome(
        var skippedChunks: Int = 0,
        var reasoningChars: Int = 0,
        var finishReason: String? = null,
        var droppedCalls: Int = 0,
    )

    /**
     * POST [body] and feed each streamed chunk to [onChunk].
     *
     * Tokens already delivered before a mid-stream failure stay delivered; the caller resets its
     * buffer before a retry, which only ever happens on a 400 raised before any token arrived.
     *
     * @param accumulator collects the native tool-call fragments the stream carries
     * @return what else the stream carried, for diagnosing an empty reply
     */
    private suspend fun streamOnce(
        body: JSONObject,
        accumulator: OpenAiToolProtocol.CallAccumulator,
        onChunk: (String) -> Unit
    ): StreamOutcome {
        val outcome = StreamOutcome()
        // Hoisted: the reader below is an ordinary lambda, with no suspend context of its own.
        val requestContext = coroutineContext
        var cancelHandle: DisposableHandle? = null
        try {
            postChat(
                body = body,
                sse = true,
                onConnected = { conn ->
                    cancelHandle = requestContext[Job]?.invokeOnCompletion { cause ->
                        if (cause != null) conn.disconnect()
                    }
                },
            ) { reader ->
                for (line in reader.lineSequence()) {
                    requestContext.ensureActive()
                    when (val event = SseChunk.parse(line)) {
                        is SseChunk.Event.Token -> onChunk(event.text)

                        is SseChunk.Event.ToolCalls -> {
                            accumulator.accept(event.deltas)
                            // Prose the same chunk carried; usually empty, never dropped.
                            if (event.text.isNotEmpty()) onChunk(event.text)
                        }

                        // Not shown, but proof the model was working; see StreamOutcome.
                        is SseChunk.Event.Reasoning ->
                            outcome.reasoningChars += event.text.length

                        // A 200 whose body carries the real error: raised so it reaches the same
                        // classifier as an HTTP-level failure instead of ending the stream empty.
                        is SseChunk.Event.Failure ->
                            throw IOException("OpenAI stream error: ${event.message}")

                        is SseChunk.Event.Finish -> outcome.finishReason = event.reason

                        SseChunk.Event.Done -> break
                        SseChunk.Event.Ignored -> Unit

                        // One bad chunk must not abort a stream that is otherwise producing text.
                        is SseChunk.Event.Malformed -> {
                            outcome.skippedChunks++
                            context.logger.warn(
                                "OpenAiBackend: skipping SSE chunk: ${event.detail}"
                            )
                        }
                    }
                }
            }
        } finally {
            cancelHandle?.dispose()
        }
        return outcome
    }

    /**
     * Which empty-reply case [outcome] describes.
     *
     * Ordered by how actionable the advice is: reasoning that ate the budget and a truncating
     * token cap both have a fix the user can apply, while an unrecognised shape only has a log.
     */
    private fun emptyReplyFailure(outcome: StreamOutcome): OpenAiFailure = when {
        outcome.reasoningChars > 0 -> OpenAiFailure.ReasoningOnly
        outcome.finishReason == "length" -> OpenAiFailure.TruncatedBeforeReply
        // Arguments that stop mid-JSON are a cut-off reply, whatever the server said stopped it.
        outcome.droppedCalls > 0 -> OpenAiFailure.TruncatedBeforeReply
        else -> OpenAiFailure.EmptyReply(outcome.skippedChunks)
    }

    /**
     * Run [attempt] with [tools] declared and, if this server refuses a tool declaration, run it
     * once more with none.
     *
     * The refusal is remembered per server and model so only the first turn pays for it, and
     * picking another model tries tools again. What it costs is
     * real: the system prompt for this run was built for native calling, so it teaches no envelope
     * and the model has no other way to reach a tool — the turn answers in prose. Servers that
     * take `tools` are the overwhelming majority, and this keeps the rest chatting rather than
     * failing outright.
     *
     * @param tools the tools this turn wants declared; an empty list skips straight through
     * @param attempt the request to make, given the tools to actually declare
     */
    private suspend fun withToolRetry(
        tools: List<ToolDefinition>,
        attempt: suspend (List<ToolDefinition>) -> Unit
    ) {
        val target = ServerModel(getBaseUrl(), getModelName())
        if (tools.isEmpty() || target in toolsRejectedBy) {
            attempt(emptyList())
            return
        }
        try {
            attempt(tools)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OpenAiHttpException) {
            if (!UnsupportedTools.rejectedIn(e.statusCode, e.body)) throw e
            toolsRejectedBy.add(target)
            // The body names what was refused; without it a refused model and a refused schema look alike.
            Log.w(
                TAG,
                "REQUEST | ${target.model} refused a tool declaration; retrying with none | " +
                    e.body.orEmpty().take(REFUSAL_BODY_PREVIEW_CHARS)
            )
            // The toast sends the user here, so this line carries what the server named too.
            context.logger.warn(
                "OpenAiBackend: ${target.model} on ${target.baseUrl} refused the tool " +
                    "declarations; the agent cannot call tools with it | " +
                    e.body.orEmpty().take(REFUSAL_BODY_PREVIEW_CHARS)
            )
            // Said out loud, not only logged: from here the agent answers but never touches the
            // project, which reads as the tools being broken. Once per server and model, since
            // the set above short-circuits every later turn.
            notifyToolsUnsupported(target)
            attempt(emptyList())
        }
    }

    /**
     * Tells the user this server cannot call tools, as a Toast: the run continues, so there is no
     * error message to carry it, and the chat's own turn is an ordinary prose answer.
     *
     * @param target the server and model that refused, both named in the message.
     */
    private fun notifyToolsUnsupported(target: ServerModel) {
        val appContext = context.androidContext.applicationContext
        val message = appContext.getString(R.string.openai_error_tools_unsupported, target.model, target.baseUrl)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Run [attempt] and, if the server rejected one optional parameter, run it once more without it.
     *
     * Compatible servers vary too much to hardcode which parameters each accepts, so the matrix is
     * discovered from the one 400 that names the offender.
     *
     * @param config supplies the model, which decides the starting tuning
     * @param attempt the request to make, given the tuning to use
     */
    private suspend fun withParameterRetry(
        config: LlmConfig,
        attempt: suspend (RequestTuning) -> Unit
    ) {
        val model = getModelName()
        val tuning = RequestTuning.forModel(model, BaseUrlPolicy.requiresApiKey(getBaseUrl()))
        try {
            attempt(tuning)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OpenAiHttpException) {
            if (e.statusCode != 400) throw e
            val param = UnsupportedParameter.nameIn(e.body) ?: throw e
            val adjusted = tuning.without(param) ?: throw e
            context.logger.info(
                "OpenAiBackend: server rejected '$param'; retrying once without it"
            )
            attempt(adjusted)
        }
    }

    /**
     * POST [messages] without streaming and return the reply text.
     *
     * @param messages the request's `messages[]` turns
     * @param config sampling settings for this request
     * @return the reply text, or "" when the server returned no choices
     */
    private suspend fun requestText(messages: JSONArray, config: LlmConfig): String {
        var text = ""
        withParameterRetry(config) { tuning ->
            val body = OpenAiRequestBuilder.body(
                messages, getModelName(), stream = false, config = config, tuning = tuning
            )
            text = postChat(body) { reader -> extractText(JSONObject(reader.readText())) }
        }
        return text
    }

    /**
     * Searches the web for [query] over the Responses API; the caller has checked the server is OpenAI.
     *
     * @param query what to look up
     * @param config supplies the reporting instructions as its system prompt
     * @return the answer with its sources, or "" when the reply carried no text
     */
    private fun requestWebSearch(query: String, config: LlmConfig): String = http.post(
        url = getBaseUrl() + OpenAiWebSearch.RESPONSES_PATH,
        apiKey = readApiKeyOrBlank(),
        body = OpenAiWebSearch.body(getModelName(), query, config.systemPrompt),
        onAccepted = { credentialFailures.clear() },
    ) { reader -> OpenAiWebSearch.answer(JSONObject(reader.readText())) }

    /** Why a search cannot run against a compatible server, worded for whoever reads the tool result. */
    private fun webSearchUnsupported(): String = try {
        context.androidContext.getString(R.string.openai_error_web_search_unsupported, getBaseUrl())
    } catch (e: Exception) {
        "Web search needs OpenAI's own API; ${getBaseUrl()} has none."
    }

    /**
     * POST [body] to the configured server's chat endpoint with the stored credential.
     *
     * Every generation goes through here, streaming or not, which is why the recorded refusal is
     * cleared here — on the status line, since a 2xx is the server accepting the key whether or not
     * the body that follows is read to the end, or cancelled, or dropped mid-stream.
     *
     * @param sse true to ask for the server-sent-events stream
     * @param onConnected receives the live connection, so the caller can disconnect it on cancel
     * @return whatever [readResponse] produced
     */
    private fun <T> postChat(
        body: JSONObject,
        sse: Boolean = false,
        onConnected: (HttpURLConnection) -> Unit = {},
        readResponse: (BufferedReader) -> T,
    ): T {
        val baseUrl = getBaseUrl()
        return try {
            http.post(
                url = baseUrl + CHAT_COMPLETIONS_PATH,
                apiKey = readApiKeyOrBlank(),
                body = body,
                sse = sse,
                onConnected = onConnected,
                onAccepted = {
                    credentialFailures.clear()
                    health.record(HealthReading.available(baseUrl))
                },
                readResponse = readResponse,
            )
        } catch (e: OpenAiHttpException) {
            throw e
        } catch (e: IOException) {
            // Also how Stop lands, which no reading should describe; a fresh check says which it was.
            checkServer()
            throw e
        }
    }

    /**
     * List what the configured server offers, split into the models each picker may show.
     *
     * Completes with an empty catalog when the server answered with none, and exceptionally on a
     * network/API failure — an HTTP one as an [OpenAiHttpException], so the caller can tell a
     * refused key from an unreachable server.
     */
    internal fun listCatalog(): CompletableFuture<ModelCatalog> = listCatalog(readApiKeyOrBlank(), getBaseUrl())

    /**
     * List what a caller-supplied credential and server offer.
     *
     * Lets the settings pane check a just-typed key or URL *before* either is persisted; the no-arg
     * [listCatalog] reads what is on disk. Nothing here touches the stored key or its cache.
     *
     * One request answers both pickers: a second round trip would let the chat and embedding lists
     * disagree about what the server offers.
     *
     * @param apiKey the candidate key, or blank for a server that needs none; never logged
     * @param baseUrl the candidate server, normalized by the caller
     */
    internal fun listCatalog(apiKey: String, baseUrl: String): CompletableFuture<ModelCatalog> =
        launchFuture(
            describeFailure = { e ->
                context.logger.warn("OpenAiBackend: model listing failed: ${e.message}")
                e
            },
        ) {
            val catalog = fetchAvailableModels(apiKey.trim(), baseUrl)
            context.logger.info(
                "OpenAiBackend: $baseUrl offers ${catalog.chat.size} chat and " +
                    "${catalog.embedding.size} embedding models"
            )
            catalog
        }

    /**
     * Runs [block] on this backend's scope and completes the returned future with its value.
     *
     * Cancelling the future cancels [block], and a closed backend fails the future at once: after
     * close() cancels the scope, launch is a silent no-op that would leave it pending forever.
     *
     * @param describeFailure turns what [block] threw into what the future fails with
     */
    private fun <T> launchFuture(
        describeFailure: (Exception) -> Throwable,
        block: suspend () -> T,
    ): CompletableFuture<T> {
        val future = CompletableFuture<T>()
        if (!scope.isActive) {
            future.completeExceptionally(IllegalStateException("OpenAI backend is closed"))
            return future
        }

        val job = scope.launch {
            try {
                future.complete(block())
            } catch (e: CancellationException) {
                future.cancel(true)
                throw e
            } catch (e: Exception) {
                future.completeExceptionally(describeFailure(e))
            }
        }
        future.cancelJobOnCancel(job)
        return future
    }

    /**
     * When the stored key was saved, or 0 when none is stored.
     *
     * Read into a local at the top of each request and carried to that request's error handler: a
     * field on the backend is overwritten by any other key read before the refusal lands.
     */
    private fun storedKeyStamp(): Long =
        openAiPrefs()?.getLong(OpenAiPreferences.KEY_API_KEY_TIMESTAMP, 0L) ?: 0L

    /**
     * The saved key, but only for the server it was saved for.
     *
     * A key entered for OpenAI must not travel to whatever server the URL is pointed at next: a
     * loopback or private-range server is reached over plain `http`, so the bearer token would
     * cross the local network in the clear. A key stored before the origin was recorded is still
     * sent — it cannot be shown to belong elsewhere, and dropping it would break an upgrade.
     */
    private fun readApiKeyOrBlank(): String {
        val savedFor = openAiPrefs()?.getString(OpenAiPreferences.KEY_API_KEY_URL, null)
        if (savedFor != null && !BaseUrlPolicy.sameOrigin(savedFor, getBaseUrl())) {
            context.logger.debug("OpenAiBackend: saved key belongs to another server; sending none")
            return ""
        }
        return keyCache.read().orEmpty()
    }

    /** Fetch and split `GET {baseUrl}/models`. Runs on the caller's (IO) coroutine. */
    private fun fetchAvailableModels(apiKey: String, baseUrl: String): ModelCatalog =
        ModelCatalog.parse(http.get(baseUrl + MODELS_PATH, apiKey)).also { recordWindows(baseUrl, it) }

    /**
     * Keeps the windows [catalog] reported, but only for the saved server: a connection test of a
     * URL not yet saved must not replace what the saved one listed.
     */
    private fun recordWindows(baseUrl: String, catalog: ModelCatalog) {
        if (baseUrl == getBaseUrl()) listedWindows.record(baseUrl, catalog.contextWindows)
    }

    /** Cancel any in-flight generation (user pressed Stop). */
    override fun cancelStreaming() {
        currentJob?.cancel()
        currentJob = null
    }

    /** Release all resources: cancel the backend scope, any in-flight request, and the key cache. */
    fun close() {
        inferenceService()?.removeBackendChangeListener(selectionWatch)
        currentJob?.cancel()
        probeJob?.cancel()
        probeJob = null
        scope.cancel()
        keyCache.clear()
    }

    /**
     * Extract the reply text of a non-streamed response.
     *
     * @param response a `chat/completions` response
     * @return the reply text, or "" when there are no choices
     */
    private fun extractText(response: JSONObject): String {
        val choices = response.optJSONArray("choices") ?: return ""
        return buildString {
            for (i in 0 until choices.length()) {
                val message = choices.optJSONObject(i)?.optJSONObject("message") ?: continue
                append(message.optString("content"))
            }
        }
    }

    /**
     * Turn a failure into one user-facing sentence.
     *
     * [OpenAiErrorFormatter] decides *what* went wrong; the wording comes from `strings.xml`. The
     * raw HTTP error body stays on the logged exception and must never reach the transcript.
     *
     * @param keyStamp when the key this request read was saved, so a refusal landing after a later
     *   save or clear is not reported against a credential that was never tried
     */
    private fun formatErrorMessage(e: Exception, keyStamp: Long): String =
        failureMessages.of(classifyFailure(e, keyStamp))

    /**
     * Decide what [e] was, recording a credential refusal for the settings pane on the way.
     *
     * @param keyStamp as for [formatErrorMessage]
     */
    private fun classifyFailure(e: Exception, keyStamp: Long): OpenAiFailure {
        val failure = OpenAiErrorFormatter.classify(
            error = e,
            modelName = getModelName(),
            hasApiKey = readApiKeyOrBlank().isNotBlank(),
            isOpenAiHost = BaseUrlPolicy.requiresApiKey(getBaseUrl()),
        )
        // Only a credential failure is recorded: any other reason says nothing about the key, and
        // filing it as one would send the user off to replace a key that works.
        if (failure.isCredentialProblem) credentialFailures.record(failure, keyStamp)
        return failure
    }

    /** [failure] as a failed response, worded for the user and typed for AI Core. */
    private fun failureResponse(failure: OpenAiFailure): LlmResponse =
        LlmResponse.failure(failureMessages.of(failure), failure.failureKind)

    /** Reports [failure] to this stream, worded for the user and typed for AI Core. */
    private fun ToolStreamCallback.fail(failure: OpenAiFailure) =
        onError(failureMessages.of(failure), failure.failureKind)
}

/**
 * Cancel [job] when this future is cancelled by its caller.
 *
 * [CompletableFuture.cancel] only flips the future's own state, so without this a caller that gives
 * up leaves the HTTP fetch running to completion for a result nobody will read.
 *
 * @param job the coroutine producing this future's value
 */
private fun <T> CompletableFuture<T>.cancelJobOnCancel(job: Job) {
    whenComplete { _, _ -> if (isCancelled) job.cancel() }
}
