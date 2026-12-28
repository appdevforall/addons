package org.appdevforall.codeonthego.plugins.aicore.viewmodel

import android.content.Context
import android.content.SharedPreferences
import org.appdevforall.codeonthego.plugins.aicore.backends.AiBackend
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.SHIPPED_ROOT
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.sharedPromptConfig
import org.appdevforall.codeonthego.plugins.aicore.tool.sources.FakeToolSource
import org.appdevforall.codeonthego.plugins.aicore.tool.sources.ToolSourceStore
import org.appdevforall.codeonthego.plugins.aicore.tool.sources.contributedTool
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService
import org.appdevforall.codeonthego.plugins.services.SharedServices
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Stand-in project namespace; the digest itself is ProjectKey's business, not this file's. */
private const val TEST_PROJECT_KEY = "a1b2c3d4e5f60718"

/** Upper bound on waiting for work the ViewModel does on its own dispatchers. */
private const val WAIT_MS = 5_000L

private const val PROVIDER = "com.example.mcp"

/**
 * One whole run on a small on-device model with more contributed tools than its prompt can list: it
 * looks a tool up, and only then may it call it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelToolLookupTest {

    private lateinit var context: Context
    private lateinit var sharedPreferences: SharedPreferences
    private lateinit var editor: SharedPreferences.Editor

    /** Backs the preferences mock; concurrent because the persist scope writes from its own thread. */
    private val stored = ConcurrentHashMap<String, String>()

    private val configScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Every ViewModel a test made, cleared before Main is reset; see [clearAndAwait]. */
    private val viewModels = mutableListOf<ChatViewModel>()

    /** The config each model turn was sent with, in order. */
    private val configs = CopyOnWriteArrayList<LlmInferenceService.LlmConfig>()

    @Before
    fun setUp() {
        // ChatViewModel's stateIn() calls run on viewModelScope, i.e. Dispatchers.Main.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        SharedServices.clear()
        context = mockk(relaxed = true)
        sharedPreferences = mockk(relaxed = true)
        editor = mockk(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns sharedPreferences
        every { sharedPreferences.getString(any(), any()) } answers {
            stored[firstArg<String>()] ?: secondArg<String?>()
        }
        every { sharedPreferences.edit() } returns editor
        every { editor.putString(any(), any()) } answers {
            val key = firstArg<String>()
            val value = secondArg<String?>()
            if (value == null) stored.remove(key) else stored[key] = value
            editor
        }
        // A run renders its prompts from this config, which the plugin loads on activation.
        runBlocking { sharedPromptConfig.preload(configScope, DirectoryPromptConfigSource(SHIPPED_ROOT)).await() }
    }

    @After
    fun tearDown() {
        clearAndAwait(viewModels)
        ToolSourceStore.shared.clear()
        SharedServices.clear()
        Dispatchers.resetMain()
        sharedPromptConfig.clear()
        configScope.cancel()
    }

    @Test
    fun givenALookup_whenTheRunGoesOn_thenTheNextTurnMayCallWhatItFoundUnderTheSamePrompt() {
        val replies = ArrayDeque(
            listOf(
                """<tool_call>{"tool":"find_tools","args":{"query":"extra_7"}}</tool_call>""",
                """<tool_call>{"tool":"respond","args":{"message":"done"}}</tool_call>""",
            )
        )
        val tools = (1..20).map { contributedTool(PROVIDER, "extra_$it") }
        ToolSourceStore.shared.register(FakeToolSource(PROVIDER, "Example", tools))
        val viewModel = newViewModelOnDevice { replies.removeFirst() }

        awaitCondition { viewModel.sendMessage("use extra 7") }
        awaitCondition { configs.size == 2 && viewModel.canChangePrompts.value }

        val (first, second) = configs.map { it.extraParams["grammar"].toString() }
        assertTrue(first.contains("find_tools"))
        assertFalse("not found yet, so not callable yet", first.contains("extra_7"))
        assertTrue("found, so callable", second.contains("extra_7"))
        // The backend reuses its work on an unchanged prompt; a tool list edited mid-run would undo that.
        assertEquals(configs[0].systemPrompt, configs[1].systemPrompt)
    }

    @Test
    fun givenAnEarlierLookup_whenTheUserSendsAnotherMessage_thenWhatItFoundIsStillCallable() {
        val replies = ArrayDeque(
            listOf(
                """<tool_call>{"tool":"find_tools","args":{"query":"extra_7"}}</tool_call>""",
                """<tool_call>{"tool":"respond","args":{"message":"done"}}</tool_call>""",
                """<tool_call>{"tool":"respond","args":{"message":"done again"}}</tool_call>""",
            )
        )
        val tools = (1..20).map { contributedTool(PROVIDER, "extra_$it") }
        ToolSourceStore.shared.register(FakeToolSource(PROVIDER, "Example", tools))
        val viewModel = newViewModelOnDevice { replies.removeFirst() }

        awaitCondition { viewModel.sendMessage("use extra 7") }
        awaitCondition { configs.size == 2 && viewModel.canChangePrompts.value }
        awaitCondition { viewModel.sendMessage("and once more") }
        awaitCondition { configs.size == 3 && viewModel.canChangePrompts.value }

        val grammar = configs[2].extraParams["grammar"].toString()
        assertTrue(grammar.contains("extra_7"))
        assertFalse("never looked up", grammar.contains("extra_8"))
    }

    /** A ViewModel on the local backend, with its own short prompt and a phone-sized window. */
    private fun newViewModelOnDevice(reply: () -> String): ChatViewModel {
        val backend = mockk<LlmInferenceService.ContextWindowReportingBackend>(relaxed = true)
        every { backend.id } returns AiBackend.LOCAL_ID
        every { backend.name } returns AiBackend.LOCAL_ID
        every { backend.isAvailable } returns true
        every { backend.contextWindowTokens } returns 4096
        every { backend.getSystemPrompt(any()) } returns "short prompt"
        val service = mockk<LlmInferenceService>(relaxed = true)
        every { service.availableBackends } returns listOf(backend)
        every { service.getBackend(any()) } returns backend
        every { service.generateCompletion(any(), any()) } returns
            CompletableFuture.completedFuture(LlmInferenceService.LlmResponse.failure("no titles"))
        every { service.generateStreamingWithTools(any(), any(), any(), any(), any()) } answers {
            configs += args.filterIsInstance<LlmInferenceService.LlmConfig>().single()
            arg<LlmInferenceService.ToolStreamCallback>(4)
                .onComplete(LlmInferenceService.LlmResponse.success(reply(), 4, 10))
        }
        SharedServices.register(LlmInferenceService::class.java, service)
        return ChatViewModel { null }.apply {
            initializeStorage(context, TEST_PROJECT_KEY)
            checkBackendAvailability()
            awaitCondition { isBackendAvailable.value }
        }.also(viewModels::add)
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition not met within ${WAIT_MS}ms" }
            Thread.sleep(10)
        }
    }
}
