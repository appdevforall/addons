package org.appdevforall.codeonthego.plugins.aicore.viewmodel

import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.shippedConfig
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.DirectoryPromptConfigSource.Companion.shippedWith
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for [AnswerReview], the second pass over an answer holding code. */
class AnswerReviewTest {

    private val draft = "Use this:\n```kotlin\nval x = 1\n```"

    @Test
    fun givenTheShippedConfig_whenChecked_thenEveryTextRenders() {
        assertEquals(emptyList<String>(), AnswerReview.problems(shippedConfig))
    }

    @Test
    fun givenAReplyWithACodeBlock_whenChecked_thenItIsReviewed() {
        assertTrue(AnswerReview.holdsCode(draft))
        assertFalse(AnswerReview.holdsCode("A ViewModel survives configuration changes."))
    }

    @Test
    fun givenCodeAfterAFailedTool_whenChecked_thenItIsNotReviewed() {
        // ADFA-7318: the bubble opens with the failure note, which a corrected draft could drop.
        assertTrue(AnswerReview.reviews(draft, failureNoted = false))
        assertFalse(AnswerReview.reviews("*The last action failed.*\n\n$draft", failureNoted = true))
    }

    @Test
    fun givenProseWithCodeAfterAFailedTool_whenTheRunGoesOn_thenItIsStillReviewed() {
        // A prose bubble carries no failure note (AgentReplyRenderer.render), so nothing to protect.
        assertEquals("B", AnswerReview.candidateAfter("A", "B", draft, lastToolFailed = true, failureNoted = false))
    }

    @Test
    fun givenTheShippedConfig_whenBuildingTheSystemPrompt_thenItCarriesTheDateAndTheEndMarker() {
        val prompt = AnswerReview.systemPrompt(shippedConfig, "Tuesday, 29 September 2026, 10:00 (UTC, UTC+00:00)")

        assertTrue(prompt.contains("Today is Tuesday, 29 September 2026"))
        assertTrue(prompt.endsWith("a line holding only ${AnswerReview.END_MARKER}."))
    }

    @Test
    fun givenEvidence_whenBuildingTheTurn_thenRequestEvidenceAndDraftAreSentVerbatim() {
        val turn = AnswerReview.prompt(shippedConfig, "Review {{this}}", "✓ web_search(query=q)\nKtor 3.6.0", draft)

        assertEquals(
            "REQUEST:\nReview {{this}}\n\nEVIDENCE:\n✓ web_search(query=q)\nKtor 3.6.0\n\nDRAFT:\n$draft",
            turn,
        )
    }

    @Test
    fun givenNoEvidence_whenBuildingTheTurn_thenTheReviewIsToldNothingWasChecked() {
        val turn = AnswerReview.prompt(shippedConfig, "q", "  ", draft)

        assertTrue(turn.contains("EVIDENCE:\nNone. No tool ran"))
    }

    @Test
    fun givenAReplyEndingOnTheMarker_whenRead_thenTheCorrectedAnswerIsReturnedWithoutIt() {
        val raw = "<think>checking</think>Fixed:\n```kotlin\nval x = 2\n```\n${AnswerReview.END_MARKER}\n"

        assertEquals("Fixed:\n```kotlin\nval x = 2\n```", AnswerReview.corrected(raw, draft))
    }

    @Test
    fun givenAReplyCutOffBeforeTheMarker_whenRead_thenTheDraftStands() {
        assertNull(AnswerReview.corrected("Fixed:\n```kotlin\nval x =", draft))
    }

    @Test
    fun givenAReplyThatChangedNothing_whenRead_thenTheDraftStands() {
        assertNull(AnswerReview.corrected("$draft\n${AnswerReview.END_MARKER}", draft))
        assertNull(AnswerReview.corrected(AnswerReview.END_MARKER, draft))
    }

    @Test
    fun givenATypoInTheLayout_whenChecked_thenItIsReportedByItsFileAndPath() {
        val config = shippedWith("layout.yml") { it.replace("{{DRAFT}}", "{{DRAFTT}}") }

        assertEquals(listOf("layout.yml: layout.answer_review: unknown name {{DRAFTT}}"), AnswerReview.problems(config))
    }

    @Test
    fun givenCodeAfterAFailedTool_whenTheRunGoesOn_thenTheEarlierCodeReplyIsNotReviewed() {
        // CodeRabbit on #183: answer A holds code, a tool call fails, answer B holds code too. B is
        // not reviewed, and A must not be either: its corrected draft would replace A's bubble.
        val afterA = AnswerReview.candidateAfter(null, "A", draft, lastToolFailed = false, failureNoted = false)
        assertEquals("A", afterA)
        assertNull(AnswerReview.candidateAfter(afterA, "B", draft, lastToolFailed = true, failureNoted = true))
    }

    @Test
    fun givenProseAfterAFailedTool_whenTheRunGoesOn_thenTheEarlierCodeReplyIsNotReviewed() {
        val prose = "The build failed: the SDK is missing."
        assertNull(AnswerReview.candidateAfter("A", "B", prose, lastToolFailed = true, failureNoted = false))
    }

    @Test
    fun givenProseWithoutAFailure_whenTheRunGoesOn_thenTheEarlierCodeReplyStaysUnderReview() {
        val prose = "That should do it."
        assertEquals("A", AnswerReview.candidateAfter("A", "B", prose, lastToolFailed = false, failureNoted = false))
    }

    @Test
    fun givenALaterReviewedCodeReply_whenTheRunGoesOn_thenItReplacesTheEarlierOne() {
        assertEquals("B", AnswerReview.candidateAfter("A", "B", draft, lastToolFailed = false, failureNoted = false))
    }
}
