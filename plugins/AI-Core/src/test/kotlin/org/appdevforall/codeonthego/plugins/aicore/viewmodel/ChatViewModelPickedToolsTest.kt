package org.appdevforall.codeonthego.plugins.aicore.viewmodel

import android.content.Context
import android.content.SharedPreferences
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.aicore.backends.AiBackend
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.SHIPPED_ROOT
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.sharedPromptConfig
import org.appdevforall.codeonthego.plugins.aicore.tool.ApprovalResult
import org.appdevforall.codeonthego.plugins.aicore.tool.sources.ContributedToolResult
import org.appdevforall.codeonthego.plugins.aicore.tool.sources.FakeToolSource
import org.appdevforall.codeonthego.plugins.aicore.tool.sources.ToolSourceStore
import org.appdevforall.codeonthego.plugins.aicore.tool.sources.contributedTool
import org.appdevforall.codeonthego.plugins.services.IdeBuildService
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
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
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
 * A run on a small on-device model: the contributed tools each message brings with it, and the turn
 * that may only answer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelPickedToolsTest {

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

    /** The conversation each model turn was sent, in order. */
    private val turns = CopyOnWriteArrayList<List<String>>()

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
    fun givenManyTools_whenAMessageIsSent_thenItBringsTheToolsItNeedsUnderTheSamePrompt() {
        registerTools(20)
        val replies = ArrayDeque(listOf(respond("done"), respond("done again")))
        val viewModel = newViewModelOnDevice { replies.removeFirst() }

        send(viewModel, "use extra 7", turnsSoFar = 1)
        send(viewModel, "now use extra 12", turnsSoFar = 2)

        val request = turns[0].last()
        assertTrue(request, request.startsWith("use extra 7\n\n"))
        assertTrue(request, request.lines().any { it.startsWith("- extra_7: ") })
        assertTrue(grammarOf(0).contains("extra_7"))
        assertFalse("not described yet, so not callable yet", grammarOf(0).contains("extra_12"))
        assertTrue(grammarOf(1).contains("extra_12"))
        assertTrue("still described in the chat, so still callable", grammarOf(1).contains("extra_7"))
        // The backend reuses its work on an unchanged prompt; a tool list changed there would undo that.
        assertEquals(configs[0].systemPrompt, configs[1].systemPrompt)
    }

    @Test
    fun givenFewTools_whenAMessageIsSent_thenNothingIsAddedToIt() {
        registerTools(4)
        val viewModel = newViewModelOnDevice { respond("done") }

        send(viewModel, "use extra 3", turnsSoFar = 1)

        assertTrue(turns[0].last(), turns[0].last().startsWith("use extra 3\n\nCurrent date and time"))
        assertEquals("use extra 3", withoutTime(turns[0].last()))
    }

    @Test
    fun givenACallRepeatedAfterItWorked_whenTheModelIsAskedToAnswer_thenItMayOnlyAnswer() {
        // What the phone test saw: the result was there, and the model made the same call again.
        registerTools(4, readOnly = true)
        val call = """<tool_call>{"tool":"extra_3","args":{}}</tool_call>"""
        val replies = ArrayDeque(listOf(call, call, respond("37 units"), respond("hello")))
        val viewModel = newViewModelOnDevice { replies.removeFirst() }
        approveEverything(viewModel)

        send(viewModel, "use extra 3", turnsSoFar = 3)
        send(viewModel, "thanks", turnsSoFar = 4)

        assertTrue(grammarOf(1).contains("extra_3"))
        assertFalse("the call is no longer possible", grammarOf(2).contains("extra_3"))
        assertFalse(grammarOf(2).contains("read_file"))
        assertTrue(grammarOf(2).contains("respond"))
        assertTrue("only for that turn", grammarOf(3).contains("extra_3"))
    }

    @Test
    fun givenABuiltInRepeatedAfterItWorked_whenTheModelIsAskedToAnswer_thenItMayStillEdit() {
        // Reading twice is not finishing: the edit the user asked for has not been tried yet.
        val call = """<tool_call>{"tool":"read_build_output","args":{}}</tool_call>"""
        val replies = ArrayDeque(listOf(call, call, respond("done")))
        val viewModel = newViewModelOnDevice(hostWithBuildOutput()) { replies.removeFirst() }

        send(viewModel, "fix the build", turnsSoFar = 3)

        assertTrue(turns[2].last(), turns[2].last().contains("already succeeded"))
        assertTrue(grammarOf(2), grammarOf(2).contains("edit_file"))
    }

    @Test
    fun givenABuiltInRepeatedAgainAfterBeingAsked_whenTheModelIsAskedOnceMore_thenItMayOnlyAnswer() {
        // The phone test's "list the app folder": the third listing ended the run with no answer.
        val call = """<tool_call>{"tool":"read_build_output","args":{}}</tool_call>"""
        val replies = ArrayDeque(listOf(call, call, call, respond("it failed"), respond("hello")))
        val viewModel = newViewModelOnDevice(hostWithBuildOutput()) { replies.removeFirst() }

        send(viewModel, "why did the build fail?", turnsSoFar = 4)
        send(viewModel, "thanks", turnsSoFar = 5)

        assertTrue(grammarOf(2), grammarOf(2).contains("read_build_output"))
        assertFalse(grammarOf(3), grammarOf(3).contains("read_build_output"))
        assertTrue(grammarOf(3).contains("respond"))
        assertTrue("only for that turn", grammarOf(4).contains("read_build_output"))
        // Earlier turns go out unchanged, so the backend can reuse its work on all of them.
        assertEquals(configs[3].systemPrompt, configs[4].systemPrompt)
        assertEquals(turns[3], turns[4].take(turns[3].size))
    }

    @Test
    fun givenToolsAlreadyDescribed_whenALaterMessageNeedsThem_thenTheyAreNotDescribedAgain() {
        registerTools(20)
        val viewModel = newViewModelOnDevice { respond("done") }

        send(viewModel, "use extra 7", turnsSoFar = 1)
        send(viewModel, "thanks", turnsSoFar = 2)

        assertEquals("thanks", withoutTime(turns[1].last()))
        assertTrue(grammarOf(1).contains("extra_7"))
    }

    @Test
    fun givenAReopenedChat_whenAShortFollowUpIsSent_thenItBringsTheToolsOfTheQuestionItFollows() {
        registerTools(20)
        val viewModel = newViewModelOnDevice { respond("done") }
        send(viewModel, "use extra 7", turnsSoFar = 1)
        val asked = viewModel.currentSessionId.value!!

        viewModel.createNewSession()
        viewModel.switchToSession(asked)
        send(viewModel, "and LM-200?", turnsSoFar = 2)

        assertTrue(turns[1].last(), turns[1].last().contains("- extra_7: "))
        assertTrue(grammarOf(1).contains("extra_7"))
    }

    private fun registerTools(count: Int, readOnly: Boolean = false) {
        val tools = (1..count).map { contributedTool(PROVIDER, "extra_$it", readOnly = readOnly) }
        val source = FakeToolSource(PROVIDER, "Example", tools)
        source.immediateOutcome = ContributedToolResult(success = true, output = "37 units")
        ToolSourceStore.shared.register(source)
    }

    private fun respond(message: String) = """<tool_call>{"tool":"respond","args":{"message":"$message"}}</tool_call>"""

    private fun grammarOf(turn: Int) = configs[turn].extraParams["grammar"].toString()

    /** Answers every approval dialog of [viewModel] until the test ends. */
    private fun approveEverything(viewModel: ChatViewModel) {
        configScope.launch {
            viewModel.approvalManager.currentApprovalRequest.filterNotNull().collect {
                viewModel.approvalManager.submitApproval(ApprovalResult.APPROVED_ONCE)
            }
        }
    }

    private fun send(viewModel: ChatViewModel, message: String, turnsSoFar: Int) {
        awaitCondition { viewModel.sendMessage(message) }
        awaitCondition { configs.size == turnsSoFar && viewModel.canChangePrompts.value }
    }

    /** A host whose last build printed something, so `read_build_output` succeeds. */
    private fun hostWithBuildOutput(): PluginContext {
        val build = mockk<IdeBuildService>(relaxed = true)
        every { build.getBuildOutput() } returns "e: A.kt:1 broken"
        val host = mockk<PluginContext>(relaxed = true)
        every { host.services.get(any<Class<Any>>()) } returns null
        every { host.services.get(IdeBuildService::class.java) } returns build
        return host
    }

    /** A ViewModel on the local backend, with its own short prompt and a phone-sized window. */
    private fun newViewModelOnDevice(host: PluginContext? = null, reply: () -> String): ChatViewModel {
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
            // The turn goes first: a test waits for the config.
            @Suppress("UNCHECKED_CAST")
            turns += (args[1] as List<LlmInferenceService.ChatMessage>).map { it.content } + args[0].toString()
            configs += args.filterIsInstance<LlmInferenceService.LlmConfig>().single()
            arg<LlmInferenceService.ToolStreamCallback>(4)
                .onComplete(LlmInferenceService.LlmResponse.success(reply(), 4, 10))
        }
        SharedServices.register(LlmInferenceService::class.java, service)
        return ChatViewModel { host }.apply {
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
