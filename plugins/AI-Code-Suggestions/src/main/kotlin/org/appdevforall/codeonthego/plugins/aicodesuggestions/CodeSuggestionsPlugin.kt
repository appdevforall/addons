package org.appdevforall.codeonthego.plugins.aicodesuggestions

import android.util.Log
import org.appdevforall.codeonthego.plugins.IPlugin
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipButton
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry
import org.appdevforall.codeonthego.plugins.services.EditorContentChangeListener
import org.appdevforall.codeonthego.plugins.services.IdeEditorService
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService
import org.appdevforall.codeonthego.plugins.services.SharedServices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "CodeSuggestionsPlugin"
private const val DEBOUNCE_MS = 800L

/**
 * AI Code Suggestions Plugin provides inline ghost-text completions.
 *
 * Listens to editor content changes, debounces 800ms, calls LLM for suggestions,
 * and displays ghost text via IdeEditorService.showInlineSuggestion().
 *
 * Features:
 * - LRU cache to avoid redundant LLM calls
 * - Debouncing to reduce LLM load while typing
 * - Language-aware suggestions (Kotlin, Java, Python, etc.)
 * - Graceful degradation when ai-core plugin not loaded
 */
class CodeSuggestionsPlugin internal constructor(
    private val mainDispatcher: CoroutineDispatcher,
) : IPlugin, DocumentationExtension {

    /** The IDE creates plugins through this no-argument constructor. */
    constructor() : this(Dispatchers.Main)

    private val scope = CoroutineScope(Dispatchers.IO)
    private lateinit var context: PluginContext
    private var editorService: IdeEditorService? = null
    private var suggestionProvider: SuggestionProvider? = null

    private var debounceJob: Job? = null

    private val contentChangeListener = EditorContentChangeListener { fileContent, cursorLine, cursorColumn, language ->
        onEditorContentChanged(fileContent, cursorLine, cursorColumn, language)
    }

    override fun initialize(context: PluginContext): Boolean {
        this.context = context
        Log.i(TAG, "CodeSuggestionsPlugin initialized")
        return true
    }

    override fun activate(): Boolean {
        Log.i(TAG, "CodeSuggestionsPlugin activating...")

        // The editor service is provided by the IDE core and must be present.
        editorService = context.services.get(IdeEditorService::class.java)
        if (editorService == null) {
            Log.w(TAG, "IdeEditorService not available - cannot display suggestions")
            return false
        }

        // The LLM service comes from the ai-core plugin, which may activate after
        // us. Don't fail activation if it isn't ready yet - resolve it lazily on
        // the first content change instead.
        tryResolveLlmService()

        // Register for content change events
        try {
            editorService!!.addContentChangeListener(contentChangeListener)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register content change listener", e)
            return false
        }

        Log.i(TAG, "CodeSuggestionsPlugin activated")
        return true
    }

    /** Lazily resolves the LLM service (from ai-core) and builds the provider. */
    private fun tryResolveLlmService(): Boolean {
        if (suggestionProvider != null) return true
        val svc = try {
            // ai-core publishes this service through SharedServices. Keep the
            // context registry fallback for IDE builds that bridge shared
            // services into PluginContext.services.
            SharedServices.get(LlmInferenceService::class.java)
                ?: context.services.get(LlmInferenceService::class.java)
        } catch (e: Exception) {
            Log.w(TAG, "Error resolving LlmInferenceService", e)
            null
        }
        if (svc != null) {
            suggestionProvider = SuggestionProvider(svc)
            Log.i(TAG, "LlmInferenceService resolved - suggestions enabled")
            return true
        }
        Log.w(TAG, "LlmInferenceService not available yet - install/activate the AI Core plugin")
        return false
    }

    override fun deactivate(): Boolean {
        Log.i(TAG, "CodeSuggestionsPlugin deactivating")
        debounceJob?.cancel()
        try {
            editorService?.removeContentChangeListener(contentChangeListener)
        } catch (e: Exception) {
            Log.e(TAG, "Error removing content listener", e)
        }
        return true
    }

    override fun dispose() {
        Log.i(TAG, "CodeSuggestionsPlugin disposed")
        // Cancel any in-flight debounce/suggestion job and tear down the scope so
        // the plugin doesn't leak coroutines after unload.
        scope.cancel()
        suggestionProvider?.clearCache()
    }

    private fun onEditorContentChanged(
        fileContent: String,
        cursorLine: Int,
        cursorColumn: Int,
        language: String,
    ) {
        if (editorService == null) return
        // ai-core may have activated after us; try to bind the LLM service now.
        if (suggestionProvider == null && !tryResolveLlmService()) return

        // Extract the word/prefix being typed (most recent word)
        val prefix = extractPrefix(fileContent, cursorLine, cursorColumn)

        // Every edit supersedes the pending request, including one that leaves no word to
        // complete: otherwise typing "fun" and a space shows a suggestion for "fun" after the space.
        debounceJob?.cancel()
        if (prefix.isEmpty() || prefix.length < 2) {
            // Too short to suggest
            editorService!!.dismissInlineSuggestion()
            return
        }

        // Debounce: start a new request once typing pauses
        debounceJob = scope.launch {
            delay(DEBOUNCE_MS)

            try {
                val suggestion = suggestionProvider!!.getSuggestion(
                    fileContent = fileContent,
                    cursorLine = cursorLine,
                    cursorColumn = cursorColumn,
                    language = language,
                    prefix = prefix
                )

                // On the main thread, where the editor applies edits and moves the cursor. The host
                // reports an edit to this plugin only after the editor has applied it, and nothing
                // reports a cursor move, so a cancel can come too late: an unmoved cursor is what
                // shows the answer still belongs where it was asked for.
                // A job that a newer keystroke cancelled never runs the block, so it can't dismiss
                // the newer job's suggestion: withContext checks for cancellation on entry and again
                // when the main thread picks the block up, and the cancel itself runs on that thread.
                withContext(mainDispatcher) {
                    val editor = editorService ?: return@withContext
                    val cursor = editor.getCurrentCursorPosition()
                    if (cursor == null || cursor.line != cursorLine || cursor.column != cursorColumn) {
                        Log.d(TAG, "Cursor moved since the request; dropping its suggestion")
                        return@withContext
                    }
                    if (suggestion.isNotEmpty()) {
                        editor.showInlineSuggestion(suggestion)
                        Log.d(TAG, "Showing suggestion: '$suggestion'")
                    } else {
                        editor.dismissInlineSuggestion()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error generating suggestion", e)
                editorService!!.dismissInlineSuggestion()
            }
        }
    }

    private fun extractPrefix(fileContent: String, cursorLine: Int, cursorColumn: Int): String {
        return try {
            val lines = fileContent.split("\n")
            if (cursorLine < 0 || cursorLine >= lines.size) return ""

            val currentLine = lines[cursorLine]
            if (cursorColumn < 0 || cursorColumn > currentLine.length) return ""

            // Get text from line start to cursor, extract the word being typed
            val beforeCursor = currentLine.substring(0, cursorColumn)
            val trimmed = beforeCursor.trimStart()
            // Find last word boundary (space, symbol, etc.)
            val lastBoundary = trimmed.indexOfLast { !it.isLetterOrDigit() && it != '_' }
            val word = if (lastBoundary == -1) trimmed else trimmed.substring(lastBoundary + 1)
            word
        } catch (e: Exception) {
            Log.w(TAG, "Error extracting prefix", e)
            ""
        }
    }

    // Strict convention: category is "plugin_<pluginId>" so host-derived tooltip lookups resolve.
    override fun getTooltipCategory(): String = "plugin_org.appdevforall.codeonthego.plugins.aicodesuggestions"

    override fun getTooltipEntries(): List<PluginTooltipEntry> = listOf(
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_PLUGIN,
            summary = "AI Code Suggestions shows inline ghost-text completions while typing - tab accepts one.",
            detail = """
                <p><b>AI Code Suggestions</b> listens to editor changes, debounces
                typing, and asks AI Core for a completion at the cursor.</p>
                <p>Accept a suggestion with the <b>&#8633;</b> key in the symbol
                row above the keyboard (or <b>Tab</b> on a hardware keyboard);
                typing on or moving the cursor dismisses it.</p>
                <p>The surrounding file context is sent to the backend selected
                in AI Core settings: with a <b>Local</b> model it stays on the
                device; with the <b>Gemini</b> backend it is sent to Google.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(
                    description = "AI Code Suggestions guide",
                    uri = "index.html",
                    order = 0
                )
            )
        )
    )

    override fun getTier3DocsAssetPath(): String = "docs"

    private companion object {
        const val TOOLTIP_TAG_PLUGIN = "plugin_code_suggestions"
    }
}
