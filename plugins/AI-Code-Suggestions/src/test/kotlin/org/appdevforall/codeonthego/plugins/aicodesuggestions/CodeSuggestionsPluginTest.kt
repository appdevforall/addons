package org.appdevforall.codeonthego.plugins.aicodesuggestions

import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.ServiceRegistry
import org.appdevforall.codeonthego.plugins.services.CursorPosition
import org.appdevforall.codeonthego.plugins.services.EditorContentChangeListener
import org.appdevforall.codeonthego.plugins.services.IdeEditorService
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import kotlin.coroutines.CoroutineContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Drives the plugin through the editor's content-change listener, as the IDE does, with a fake
 * editor and a fake LLM. The plugin waits 800 ms before asking the LLM, so a test that expects
 * no request waits 2 s for one. The editor's cursor is [cursor]: [type] puts it at the end of the
 * text, and a test can move it without reporting an edit, as the editor does before the host tells
 * the plugin.
 */
class CodeSuggestionsPluginTest {

    private val prompts = LinkedBlockingQueue<String>()
    private val shown = LinkedBlockingQueue<String>()

    /** Gates the fake LLM's answer: a test that must act while the model works replaces it with a pending one. */
    @Volatile
    private var modelAnswer = CompletableFuture.completedFuture(Unit)

    /** One entry each time the plugin has finished the main-thread block that checks the cursor and shows the answer. */
    private val answerProcessed = LinkedBlockingQueue<Unit>()

    /** One entry per cursor read: true if it returned, false if it threw, so a failure can't pass as a drop. */
    private val cursorReads = LinkedBlockingQueue<Boolean>()

    private val mainThread = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            try {
                block.run()
            } finally {
                answerProcessed.add(Unit)
            }
        }
    }
    private val plugin = CodeSuggestionsPlugin(mainThread)
    private lateinit var listener: EditorContentChangeListener

    @Volatile
    private var cursor: CursorPosition? = null

    @Before
    fun setUp() {
        val captured = slot<EditorContentChangeListener>()
        val editor = mockk<IdeEditorService>(relaxed = true)
        every { editor.addContentChangeListener(capture(captured)) } just Runs
        every { editor.showInlineSuggestion(any()) } answers { shown.add(firstArg()) }
        // As the IDE's IdeEditorServiceImpl does: the cursor is read-gated, and a plugin holds only
        // the permissions its manifest declares.
        every { editor.getCurrentCursorPosition() } answers {
            if (READ !in declaredPermissions()) {
                cursorReads.add(false)
                throw SecurityException("Plugin is missing required permissions: FILESYSTEM_READ")
            }
            cursorReads.add(true)
            cursor
        }

        val llm = mockk<LlmInferenceService>()
        every { llm.generateCompletion(any(), any()) } answers {
            prompts.add(firstArg())
            modelAnswer.thenApply { LlmInferenceService.LlmResponse.success(COMPLETION, 1, 1L) }
        }

        val services = mockk<ServiceRegistry>()
        every { services.get(IdeEditorService::class.java) } returns editor
        every { services.get(LlmInferenceService::class.java) } returns llm
        val context = mockk<PluginContext>()
        every { context.services } returns services

        assertTrue(plugin.initialize(context))
        assertTrue(plugin.activate())
        listener = captured.captured
    }

    @After
    fun tearDown() {
        plugin.deactivate()
        plugin.dispose()
    }

    @Test
    fun aWordOfTwoLettersOrMoreGetsASuggestion() {
        type("fun")

        assertEquals(COMPLETION, shown.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun aSpaceAfterAWordCancelsThatWordsPendingSuggestion() {
        type("fun")
        type("fun ")

        assertNull("the LLM was asked to complete the word left behind", prompts.poll(2, TimeUnit.SECONDS))
        assertTrue("a suggestion appeared after the space: $shown", shown.isEmpty())
    }

    @Test
    fun aOneLetterWordCancelsThePreviousWordsPendingSuggestion() {
        type("fun")
        type("fun x")

        assertNull("the LLM was asked to complete the word left behind", prompts.poll(2, TimeUnit.SECONDS))
        assertTrue("a suggestion appeared after the one-letter word: $shown", shown.isEmpty())
    }

    @Test
    fun aCursorMoveWhileTheModelWorksDropsItsAnswer() {
        modelAnswer = CompletableFuture()
        type("fun")
        assertNotNull("the LLM was never asked", prompts.poll(5, TimeUnit.SECONDS))
        cursor = CursorPosition(0, 0, 0)
        modelAnswer.complete(Unit)

        assertAnswerWasCheckedAndDropped("the answer for \"fun\" appeared at the moved cursor")
    }

    @Test
    fun anEditTheHostHasNotReportedYetDropsTheAnswer() {
        modelAnswer = CompletableFuture()
        type("fun")
        assertNotNull("the LLM was never asked", prompts.poll(5, TimeUnit.SECONDS))
        // The editor has applied a space, but its content-change report hasn't reached the plugin.
        cursor = CursorPosition(0, 4, 4)
        modelAnswer.complete(Unit)

        assertAnswerWasCheckedAndDropped("the answer for \"fun\" appeared after the space")
    }

    /**
     * Waits until the plugin has processed the model's answer, so that "nothing shown" means the
     * cursor check dropped it, not that processing was slow or failed: the cursor read must have
     * returned, and the main-thread block must have finished.
     */
    private fun assertAnswerWasCheckedAndDropped(message: String) {
        assertEquals("the plugin never read the cursor", true, cursorReads.poll(5, TimeUnit.SECONDS))
        assertNotNull("the plugin never finished processing the answer", answerProcessed.poll(5, TimeUnit.SECONDS))
        assertTrue("$message: $shown", shown.isEmpty())
    }

    /** Reports [text] as a one-line Kotlin file with the cursor at its end. */
    private fun type(text: String) {
        cursor = CursorPosition(0, text.length, text.length)
        listener.onContentChanged(text, 0, text.length, "kotlin")
    }

    private companion object {
        const val COMPLETION = "ction main() {"
        const val READ = "filesystem.read"

        /** The `plugin.permissions` this plugin's manifest declares. Gradle runs tests in the module folder. */
        fun declaredPermissions(): Set<String> {
            val manifest = File("src/main/AndroidManifest.xml")
            val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                .newDocumentBuilder().parse(manifest)
            val metaData = doc.getElementsByTagName("meta-data")
            for (i in 0 until metaData.length) {
                val element = metaData.item(i) as Element
                if (element.getAttributeNS(ANDROID_NS, "name") == "plugin.permissions") {
                    return element.getAttributeNS(ANDROID_NS, "value").split(',').map { it.trim() }.toSet()
                }
            }
            return emptySet()
        }

        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
