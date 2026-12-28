package org.appdevforall.codeonthego.plugins.aicodesuggestions

import org.appdevforall.codeonthego.plugins.services.LlmInferenceService
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture

/** What the provider asks the LLM for, and how it cleans up the reply. */
class SuggestionProviderTest {

    @Test
    fun theRequestSendsNoStopSequences() {
        // Claude's API rejects a whitespace-only stop sequence, and a fence stop empties a reply
        // that opens with a fence (ADFA-7286).
        val config = slot<LlmInferenceService.LlmConfig>()
        val llm = mockk<LlmInferenceService>()
        every { llm.generateCompletion(any(), capture(config)) } answers {
            CompletableFuture.completedFuture(LlmInferenceService.LlmResponse.success("foo()", 1, 1L))
        }

        val suggestion = runBlocking {
            SuggestionProvider(llm).getSuggestion("val x = fo", 0, 10, "kotlin", "fo")
        }

        assertEquals("foo()", suggestion)
        assertTrue(
            "stop sequences were sent: ${config.captured.stopSequences}",
            config.captured.stopSequences.isNullOrEmpty(),
        )
    }

    @Test
    fun aReplyWithALeadingBlankLineKeepsItsCode() {
        assertEquals("foo()", SuggestionProvider.sanitizeCompletion("\n\nfoo()"))
    }

    @Test
    fun aLeadInLineBeforeAFencedBlockIsDropped() {
        assertEquals(
            "foo()",
            SuggestionProvider.sanitizeCompletion("Here is the completion:\n\n```kotlin\nfoo()\n```"),
        )
    }

    @Test
    fun aReplyThatOpensWithAFenceKeepsItsCode() {
        assertEquals("foo()", SuggestionProvider.sanitizeCompletion("```kotlin\nfoo()\n```"))
    }

    @Test
    fun aUsableLineBeforeAFencedBlockWinsOverTheBlock() {
        assertEquals(
            "foo()",
            SuggestionProvider.sanitizeCompletion("foo()\n\n```kotlin\nbar()\n```"),
        )
    }

    @Test
    fun aSentenceLeadInBeforeAFencedBlockIsDropped() {
        assertFencedCodeWins("Sure, here's the completion.")
    }

    @Test
    fun anExclamationLeadInBeforeAFencedBlockIsDropped() {
        assertFencedCodeWins("Here you go!")
    }

    @Test
    fun aOneWordColonLeadInBeforeAFencedBlockIsDropped() {
        assertFencedCodeWins("Completion:")
    }

    @Test
    fun aParenthesisedColonLeadInBeforeAFencedBlockIsDropped() {
        assertFencedCodeWins("Here is the completion (Kotlin):")
    }

    @Test
    fun anAssignmentBeforeAFencedBlockWinsOverTheBlock() {
        assertEquals(
            "val x = 1",
            SuggestionProvider.sanitizeCompletion("val x = 1\n```kotlin\nbar()\n```"),
        )
    }

    @Test
    fun aFenceOpenerWithAnyLanguageTagYieldsTheFencedCode() {
        // The IDE's own language ids (EditorProviderImpl.languageIdForFile), plus an unknown tag.
        for (tag in listOf("yaml", "markdown", "html", "css", "properties", "shell", "toml", "frobnicate")) {
            assertEquals(tag, "key: value", SuggestionProvider.sanitizeCompletion("```$tag\nkey: value\n```"))
        }
    }

    @Test
    fun aFourBacktickFenceKeepsItsCode() {
        assertEquals("foo()", SuggestionProvider.sanitizeCompletion("````kotlin\nfoo()\n````"))
    }

    @Test
    fun aOneLineFencedBlockKeepsItsCode() {
        assertEquals("foo(x)", SuggestionProvider.sanitizeCompletion("```kotlin foo(x)```"))
        assertEquals("foo(x)", SuggestionProvider.sanitizeCompletion("```foo(x)```"))
    }

    private fun assertFencedCodeWins(leadIn: String) {
        assertEquals("foo()", SuggestionProvider.sanitizeCompletion("$leadIn\n```kotlin\nfoo()\n```"))
    }
}
