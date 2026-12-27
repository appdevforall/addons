package org.appdevforall.codeonthego.plugins.aicore.viewmodel

import android.content.Context
import android.content.SharedPreferences
import org.appdevforall.codeonthego.plugins.aicore.models.AgentState
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.SHIPPED_ROOT
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.sharedPromptConfig
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage.Role
import org.appdevforall.codeonthego.plugins.services.SharedServices
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
import org.junit.Before
import org.junit.Test

private const val PROJECT_KEY = "a1b2c3d4e5f60718"
private const val WAIT_MS = 5_000L
private const val RESPOND_REPLY = """<tool_call>{"tool":"respond","args":{"message":"done"}}</tool_call>"""

/**
 * What [ChatViewModel] wires around the agent loop for a natively calling backend (ADFA-7340): the shipped call
 * wording reaches the model's next turn, and the evidence the answer review reads lives exactly one run.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelBareCallTest {

    private lateinit var context: Context
    private val stored = ConcurrentHashMap<String, String>()
    private val configScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val viewModels = mutableListOf<ChatViewModel>()
    private val sentHistories = CopyOnWriteArrayList<List<LlmInferenceService.ChatMessage>>()
    private val sentPrompts = CopyOnWriteArrayList<String>()

    /** The size of the run's evidence as each model turn started, in order. */
    private val evidenceSizes = CopyOnWriteArrayList<Int>()
    private val generated = AtomicInteger()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        SharedServices.clear()
        context = mockk(relaxed = true)
        val prefs = mockk<SharedPreferences>(relaxed = true)
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { prefs.getString(any(), any()) } answers { stored[firstArg<String>()] ?: secondArg<String?>() }
        every { prefs.edit() } returns editor
        every { editor.putString(any(), any()) } answers {
            val value = secondArg<String?>()
            if (value == null) stored.remove(firstArg<String>()) else stored[firstArg()] = value
            editor
        }
        runBlocking { sharedPromptConfig.preload(configScope, DirectoryPromptConfigSource(SHIPPED_ROOT)).await() }
    }

    @After
    fun tearDown() {
        clearAndAwait(viewModels)
        SharedServices.clear()
        Dispatchers.resetMain()
        sharedPromptConfig.clear()
        configScope.cancel()
    }

    @Test
    fun givenANativeCallWithNoProse_whenTheRunContinues_thenTheNextTurnSeesTheShippedCallWording() {
        val viewModel = newViewModel()

        send(viewModel, "read a.kt")

        // Turn 2's history: the prompt, the model's own call in the shipped words, then the call's result
        // carrying its id. The prompt is empty: a prompt is a user turn, and would lose that id.
        val second = sentHistories[1]
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL), second.map { it.role })
        assertEquals("Calling no_such_tool with path=a.kt.", second[1].content)
        assertEquals("id1", second[2].toolCallId)
        assertEquals("no_such_tool", second[2].toolName)
        assertEquals("", sentPrompts[1])
    }

    @Test
    fun givenAToolRan_whenTheNextTurnStarts_thenItsOutputIsEvidenceAndItIsGoneWhenTheRunFinishes() {
        val viewModel = newViewModel()

        send(viewModel, "read a.kt")

        assertEquals(listOf(0, 1), evidenceSizes.toList())
        // finishActivity runs in the run's last finally, after the state turns Idle.
        awaitCondition { evidenceOf(viewModel).isEmpty() }
    }

    @Test
    fun givenARunThatRanATool_whenANewRunStarts_thenItsFirstTurnHasNoEvidence() {
        val viewModel = newViewModel()
        send(viewModel, "read a.kt")
        evidenceSizes.clear()

        send(viewModel, "again")

        assertEquals(0, evidenceSizes.first())
        awaitCondition { evidenceOf(viewModel).isEmpty() }
    }

    @Test
    fun givenANativeCallBesideProse_whenTheRunContinues_thenTheNextTurnSeesTheProseThenTheShippedCallWording() {
        val viewModel = newViewModel(firstWritten = "Reading it.")

        send(viewModel, "read a.kt")

        assertEquals(
            listOf(Role.USER to "read a.kt", Role.ASSISTANT to "Reading it.\n\nCalling no_such_tool with path=a.kt."),
            sentHistories[1].dropLast(1).map { it.role to it.content },
        )
        assertEquals(Role.TOOL, sentHistories[1].last().role)
    }

    @Test
    fun givenARunAnsweredByANativeRespondWithNoProse_whenAFollowUpIsSent_thenItsHistoryEndsOnTheAnswer() {
        // The phone's shape (ADFA-7340): the follow-up's history ended on the last tool result, so the model did
        // not know what it had answered.
        val viewModel = newViewModel(nativeAnswer = true)
        send(viewModel, "read a.kt")

        send(viewModel, "and b.kt?")

        val followUp = sentHistories[2]
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT), followUp.map { it.role })
        assertEquals("done", followUp.last().content)
        assertEquals("and b.kt?", sentPrompts[2])
    }

    @Test
    fun givenARunAnsweredByANativeRespondWithNoProse_whenTheChatIsRestored_thenTheFollowUpStillSeesTheAnswer() {
        send(newViewModel(nativeAnswer = true), "read a.kt")

        // A new ViewModel on the same storage rebuilds the history from the saved bubbles.
        send(newViewModel(nativeAnswer = true), "and b.kt?")

        val followUp = sentHistories[2]
        assertEquals(Role.ASSISTANT, followUp.last().role)
        assertEquals("done", followUp.last().content)
    }

    @Test
    fun givenStaleEvidenceLeftBehind_whenANewRunStarts_thenItIsClearedBeforeTheFirstTurn() {
        // finishActivity clears the evidence on every exit that ran a tool, so no real run leaves any behind;
        // seeding it is the only way to see the start-of-run clear on its own.
        val viewModel = newViewModel()
        @Suppress("UNCHECKED_CAST")
        (evidenceOf(viewModel) as MutableList<AnswerReview.Evidence>).add(AnswerReview.Evidence("stale"))

        send(viewModel, "read a.kt")

        assertEquals(0, evidenceSizes.first())
    }

    private fun evidenceOf(viewModel: ChatViewModel): List<*> {
        val field = ChatViewModel::class.java.getDeclaredField("runEvidence").apply { isAccessible = true }
        return field.get(viewModel) as List<*>
    }

    /** Sends [text] and waits for its run to finish. */
    private fun send(viewModel: ChatViewModel, text: String) {
        generated.set(0)
        val turns = sentHistories.size
        awaitCondition { viewModel.sendMessage(text) }
        awaitCondition { sentHistories.size >= turns + 2 && viewModel.agentState.value !is AgentState.Processing }
        awaitCondition { viewModel.canChangePrompts.value || viewModel.agentState.value is AgentState.Error }
    }

    /**
     * A ViewModel whose backend answers each run's first turn with a native call that wrote no prose, and
     * its second with the terminal tool. The tool does not exist, so the call fails; that is still a result.
     */
    private fun newViewModel(firstWritten: String = "", nativeAnswer: Boolean = false): ChatViewModel {
        val backend = mockk<LlmInferenceService.ContextWindowReportingBackend>(relaxed = true)
        every { backend.id } returns "claude"
        every { backend.name } returns "claude"
        every { backend.isAvailable } returns true
        every { backend.contextWindowTokens } returns 200_000
        val service = mockk<LlmInferenceService>(relaxed = true)
        every { service.availableBackends } returns listOf(backend)
        every { service.getBackend(any()) } returns backend
        every { service.generateCompletion(any(), any()) } returns
            CompletableFuture.completedFuture(LlmInferenceService.LlmResponse.failure("no titles"))
        every { service.generateStreamingWithTools(any(), any(), any(), any(), any()) } answers {
            sentHistories += arg<List<LlmInferenceService.ChatMessage>>(1).toList()
            sentPrompts += arg<String>(0)
            evidenceSizes += evidenceSize()
            val callback = arg<LlmInferenceService.ToolStreamCallback>(4)
            if (generated.getAndIncrement() == 0) {
                callback.onToolCall(LlmInferenceService.ToolCallRequest("id1", "no_such_tool", mapOf("path" to "a.kt")))
                callback.onComplete(LlmInferenceService.LlmResponse.success(firstWritten, 4, 10))
            } else if (nativeAnswer) {
                callback.onToolCall(LlmInferenceService.ToolCallRequest("id2", "respond", mapOf("message" to "done")))
                // A restored chat keeps only a finished bubble, one with a duration.
                Thread.sleep(2)
                callback.onComplete(LlmInferenceService.LlmResponse.success("", 4, 10))
            } else {
                callback.onComplete(LlmInferenceService.LlmResponse.success(RESPOND_REPLY, 4, 10))
            }
        }
        SharedServices.register(LlmInferenceService::class.java, service)
        return ChatViewModel { null }.apply {
            initializeStorage(context, PROJECT_KEY)
            checkBackendAvailability()
            awaitCondition { isBackendAvailable.value }
        }.also(viewModels::add).also { current = it }
    }

    private var current: ChatViewModel? = null

    private fun evidenceSize(): Int = current?.let { evidenceOf(it).size } ?: 0

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition not met within ${WAIT_MS}ms" }
            Thread.sleep(10)
        }
    }
}
