package org.appdevforall.codeonthego.plugins.aicore.viewmodel

import android.content.Context
import android.content.SharedPreferences
import org.appdevforall.codeonthego.plugins.aicore.models.AgentState
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.SHIPPED_ROOT
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.sharedPromptConfig
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService
import org.appdevforall.codeonthego.plugins.services.SharedServices
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val WAIT_MS = 5_000L

private const val PROSE_CODE_ANSWER = "Here is the fix:\n```kotlin\nval x = 1\n```"

private const val CORRECTED = "Here is the fix:\n```kotlin\nval x = 2\n```"

/**
 * A prose answer holding code after a failed tool call is still reviewed once the run completes,
 * past the finish request's `respond` recap (ADFA-7318).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelAnswerReviewTest {

    private val stored = ConcurrentHashMap<String, String>()
    private val configScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val viewModels = mutableListOf<ChatViewModel>()
    private lateinit var context: Context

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
            if (value == null) stored.remove(firstArg<String>()) else stored[firstArg<String>()] = value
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
    fun givenProseWithCodeAfterAFailedTool_whenTheRunFinishesWithARespondRecap_thenTheProseIsReviewed() {
        val (viewModel, reviewed) = run(
            """<tool_call>{"tool":"no_such_tool","args":{}}</tool_call>""",
            PROSE_CODE_ANSWER,
            """<tool_call>{"tool":"respond","args":{"message":"Done."}}</tool_call>""",
        )

        assertEquals("the prose answer was not reviewed", 1, reviewed)
        assertTrue(viewModel.messages.value.any { it.text == CORRECTED })
    }

    @Test
    fun givenProseWithCodeThenAFailedTool_whenTheRunFinishes_thenTheProseIsNotReviewed() {
        // Its corrected draft would rewrite a bubble above the failure.
        val (_, reviewed) = run(
            """<tool_call>{"tool":"no_such_tool","args":{}}</tool_call>""",
            PROSE_CODE_ANSWER,
            """<tool_call>{"tool":"other_missing_tool","args":{}}</tool_call>""",
            """<tool_call>{"tool":"respond","args":{"message":"That failed too."}}</tool_call>""",
        )

        assertEquals("the superseded answer was reviewed", 0, reviewed)
    }

    /** Runs one message whose model turns are [replies]; returns how many reviews were asked for. */
    private fun run(vararg replies: String): Pair<ChatViewModel, Int> {
        val turn = AtomicInteger()
        val reviewed = AtomicInteger()
        val backend = mockk<LlmInferenceService.ContextWindowReportingBackend>(relaxed = true)
        every { backend.id } returns "claude"
        every { backend.name } returns "claude"
        every { backend.isAvailable } returns true
        every { backend.contextWindowTokens } returns 100_000
        val service = mockk<LlmInferenceService>(relaxed = true)
        every { service.availableBackends } returns listOf(backend)
        every { service.getBackend(any()) } returns backend
        // The title request is refused; the review request is the one carrying the draft.
        every { service.generateCompletion(any(), any()) } answers {
            val response = if (firstArg<String>().contains("val x = 1")) {
                reviewed.incrementAndGet()
                LlmInferenceService.LlmResponse.success("$CORRECTED\n${AnswerReview.END_MARKER}", 4, 10)
            } else {
                LlmInferenceService.LlmResponse.failure("no titles")
            }
            CompletableFuture.completedFuture(response)
        }
        every { service.generateStreamingWithTools(any(), any(), any(), any(), any()) } answers {
            val text = replies.getOrElse(turn.getAndIncrement()) { replies.last() }
            arg<LlmInferenceService.ToolStreamCallback>(4)
                .onComplete(LlmInferenceService.LlmResponse.success(text, 4, 10))
        }
        SharedServices.register(LlmInferenceService::class.java, service)
        val viewModel = ChatViewModel { null }.apply {
            initializeStorage(context, "a1b2c3d4e5f60718")
            checkBackendAvailability()
            awaitCondition { isBackendAvailable.value }
        }.also(viewModels::add)

        awaitCondition { viewModel.sendMessage("Fix my build") }
        awaitCondition { turn.get() >= replies.size && viewModel.agentState.value !is AgentState.Processing }
        awaitCondition { viewModel.canChangePrompts.value || viewModel.agentState.value is AgentState.Error }
        assertEquals(replies.size, turn.get())
        return viewModel to reviewed.get()
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition not met within ${WAIT_MS}ms" }
            Thread.sleep(10)
        }
    }
}
