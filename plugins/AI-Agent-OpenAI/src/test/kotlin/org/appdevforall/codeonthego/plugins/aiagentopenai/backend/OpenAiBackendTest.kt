package org.appdevforall.codeonthego.plugins.aiagentopenai.backend

import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.CancellableBackend
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.HistoryCapableBackend
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.LlmBackend
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ToolCallingBackend
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.SystemPromptRequest
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What this backend declares to the caller. Each interface is optional, so dropping one compiles
 * and degrades silently — which is the only way these regress.
 */
class OpenAiBackendTest {

    private val backend = OpenAiBackend(mockk(relaxed = true), promptConfig = { null })

    @Test
    fun givenConfigNotYetLoaded_whenAskedForItsPrompt_thenItReturnsNullInsteadOfBlocking() {
        // Null is the contract's "no prompt of my own": ai-core then sends its default prompt.
        assertNull(backend.getSystemPrompt(SystemPromptRequest(emptyList(), null, "app/Main.kt")))
    }

    @Test
    fun givenTheBackend_whenAskedForItsIdentity_thenItRegistersAsOpenAi() {
        assertEquals("openai", backend.getId())
    }

    @Test
    fun givenTheBackend_whenAskedForItsCapabilities_thenItDeclaresToolCallingToo() {
        // Dropping ToolCallingBackend drops the agent back to parsing calls out of the reply text,
        // and takes the prompt's envelope instructions with it (ADFA-5410).
        val declared: LlmBackend = backend

        assertTrue(declared is HistoryCapableBackend)
        assertTrue(declared is CancellableBackend)
        assertTrue(declared is ToolCallingBackend)
    }
}
