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
        assertEquals("B", AnswerReview.candidateAfter(null, "B", draft, failureNoted = false))
    }

    @Test
    fun givenTheShippedConfig_whenBuildingTheSystemPrompt_thenItCarriesTheDateAndTheEndMarker() {
        val prompt = AnswerReview.systemPrompt(shippedConfig, "Tuesday, 29 September 2026, 10:00 (UTC, UTC+00:00)")

        assertTrue(prompt.contains("Today is Tuesday, 29 September 2026"))
        assertTrue(prompt.endsWith("a line holding only ${AnswerReview.END_MARKER}."))
    }

    @Test
    fun givenEvidence_whenBuildingTheTurn_thenRequestEvidenceAndDraftAreSentVerbatim() {
        val turn = AnswerReview.prompt(shippedConfig, "Review {{this}}", listOf(AnswerReview.Evidence("✓ web_search(query=q)\nKtor 3.6.0")), draft)

        assertEquals(
            "REQUEST:\nReview {{this}}\n\nEVIDENCE:\n✓ web_search(query=q)\nKtor 3.6.0\n\nDRAFT:\n$draft",
            turn,
        )
    }

    @Test
    fun givenNoEvidence_whenBuildingTheTurn_thenTheReviewIsToldNothingWasChecked() {
        val turn = AnswerReview.prompt(shippedConfig, "q", listOf(AnswerReview.Evidence("  ")), draft)

        assertTrue(turn.contains("EVIDENCE:\nNone. No tool ran"))
    }

    @Test
    fun givenSeveralEntries_whenJoined_thenTheyKeepTheirOrderAndNothingIsMarked() {
        assertEquals("first\n\nsecond", AnswerReview.evidenceText(ev("first", " second ")))
    }

    @Test
    fun givenMoreLargeEntriesThanFit_whenJoined_thenTheNewestSurvivesWholeAndAMarkerSaysWhatWentMissing() {
        val entries = (1..10).map { "entry$it " + "x".repeat(12_000) } + ("newest " + "y".repeat(12_000))

        val text = AnswerReview.evidenceText(ev(entries))

        assertTrue(text.length <= AnswerReview.EVIDENCE_CHARS)
        assertTrue(text.endsWith(entries.last()))
        assertTrue(text.startsWith("[") && text.lineSequence().first().contains("tool outputs were left out"))
        val kept = text.substringAfter("\n\n").split("\n\n")
        assertEquals(entries.takeLast(kept.size), kept)
        assertEquals("[${entries.size - kept.size} tool outputs were left out to fit.]", text.lineSequence().first())
    }

    @Test
    fun givenOneEntryLeftOut_whenJoined_thenTheMarkerIsSingular() {
        val entries = listOf("a".repeat(30_000), "b".repeat(30_000))

        val text = AnswerReview.evidenceText(ev(entries))

        assertTrue(text.startsWith("[1 tool output was left out to fit.]\n\nb"))
    }

    @Test
    fun givenATurnThatIsTheDraft_whenCorrected_thenTheCorrectionReplacesIt() {
        assertEquals("fixed", AnswerReview.correctedTurn("the draft", "the draft", "fixed"))
    }

    @Test
    fun givenATurnThatIsTheDraftThenACallText_whenCorrected_thenTheCallTextStays() {
        assertEquals(
            "fixed\n\nCalling read_file with path=a.kt.",
            AnswerReview.correctedTurn("the draft\n\nCalling read_file with path=a.kt.", "the draft", "fixed"),
        )
    }

    @Test
    fun givenAnotherTurn_whenCorrected_thenItIsNotTheDrafts() {
        assertNull(AnswerReview.correctedTurn("the draft, longer", "the draft", "fixed"))
        assertNull(AnswerReview.correctedTurn("other", "the draft", "fixed"))
    }

    @Test
    fun givenARecapThatStartsWithTheDraft_whenTheDraftIsLocated_thenItsOwnTurnIsChosen() {
        val draft = "```kotlin\nval a = 1\n```"
        val turns = listOf("question", draft, "finish up", draft + "\n\nrecap prose")
        val assistant = listOf(null, turns[1], null, turns[3])

        assertEquals(1, AnswerReview.draftTurnIndex(assistant, draft, 1))
    }

    @Test
    fun givenARecordedPositionThatNoLongerHoldsTheDraft_whenLocated_thenTheLastMatchIsUsed() {
        assertEquals(1, AnswerReview.draftTurnIndex(listOf(null, "the draft", "other"), "the draft", 2))
        assertEquals(-1, AnswerReview.draftTurnIndex(listOf(null, "other"), "the draft", 5))
    }

    @Test
    fun givenABlankDraft_whenLocated_thenNoTurnIsChosen() {
        val assistant = listOf(null, "\n\nEarlier answer", null)

        assertEquals(-1, AnswerReview.draftTurnIndex(assistant, "", 2))
        assertEquals(-1, AnswerReview.draftTurnIndex(assistant, "", -1))
        // A whitespace draft would otherwise match a turn that starts with it and a blank line.
        assertEquals(-1, AnswerReview.draftTurnIndex(listOf(null, " \n\nread_file(path=A.kt)"), " ", 1))
    }

    @Test
    fun givenAWebSearchThenManyLargeFileReads_whenJoined_thenTheSearchSurvivesAndTheOldestReadsGo() {
        val search = "✓ web_search(query=ktor)\nKtor 3.6.0 is current"
        val reads = (1..12).map { "✓ read_file(path=F$it.kt)\nF$it " + "x".repeat(12_000) }

        val text = AnswerReview.evidenceText(listOf(AnswerReview.Evidence(search, keep = true)) + reads.map { AnswerReview.Evidence(it) })

        assertTrue(text.length <= AnswerReview.EVIDENCE_CHARS)
        val body = text.substringAfter("\n\n")
        assertTrue(body.startsWith(search))
        assertTrue(body.endsWith(reads.last()))
        assertFalse(text.contains("F1.kt"))
        val kept = body.split("\n\n").drop(1)
        assertEquals(reads.takeLast(kept.size), kept)
        assertEquals("[${reads.size - kept.size} tool outputs were left out to fit.]", text.lineSequence().first())
    }

    @Test
    fun givenWebOutputsAloneOverTheLimit_whenJoined_thenTheNewestSurviveAndTheProjectOutputGoesFirst() {
        val searches = (1..8).map { "search$it " + "w".repeat(12_000) }
        val entries = listOf(AnswerReview.Evidence("read tiny")) + searches.map { AnswerReview.Evidence(it, keep = true) }

        val text = AnswerReview.evidenceText(entries)

        assertTrue(text.length <= AnswerReview.EVIDENCE_CHARS)
        assertFalse(text.contains("read tiny"))
        val kept = text.substringAfter("\n\n").split("\n\n")
        assertEquals(searches.takeLast(kept.size), kept)
        assertEquals("[${entries.size - kept.size} tool outputs were left out to fit.]", text.lineSequence().first())
    }

    @Test
    fun givenFiveLargeWebOutputsThenASmallProjectOutput_whenJoined_thenTheNewestProjectOutputSurvives() {
        val searches = (1..5).map { "search$it " + "w".repeat(12_000) }
        val sql = "✓ read_sql_template(template=a.sql.peb)\nSELECT 1;"

        val text = AnswerReview.evidenceText(
            searches.map { AnswerReview.Evidence(it, keep = true) } + AnswerReview.Evidence(sql),
        )

        assertTrue(text.length <= AnswerReview.EVIDENCE_CHARS)
        assertTrue(text.endsWith(sql))
        assertTrue(text.lineSequence().first().contains("tool output"))
    }

    private fun ev(vararg texts: String) = texts.map { AnswerReview.Evidence(it) }

    private fun ev(texts: List<String>) = texts.map { AnswerReview.Evidence(it) }

    @Test
    fun givenOneEntryOverTheLimit_whenJoined_thenItIsCutToFit() {
        val text = AnswerReview.evidenceText(ev("z".repeat(AnswerReview.EVIDENCE_CHARS + 5)))

        assertEquals(AnswerReview.EVIDENCE_CHARS, text.length)
        assertTrue(text.startsWith("[The tool output was cut to fit.]\n\nzzz"))
        assertFalse(text.contains("[0 "))
    }

    @Test
    fun givenAnOldEntryLeftOutAndTheNewestCut_whenJoined_thenOneMarkerSaysBoth() {
        val text = AnswerReview.evidenceText(ev("a".repeat(100), "b".repeat(AnswerReview.EVIDENCE_CHARS + 5)))

        assertEquals(AnswerReview.EVIDENCE_CHARS, text.length)
        assertTrue(
            text.startsWith("[1 tool output was left out and the one kept was cut to fit.]\n\nbbb"),
        )
    }

    @Test
    fun givenEntriesThatFit_whenJoined_thenThereIsNoMarker() {
        assertFalse(AnswerReview.evidenceText(ev("a", "b")).startsWith("["))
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
        // The failed call cleared A (ChatViewModel.executeToolCalls), so B starts from null.
        assertEquals("A", AnswerReview.candidateAfter(null, "A", draft, failureNoted = false))
        assertNull(AnswerReview.candidateAfter(null, "B", draft, failureNoted = true))
    }

    @Test
    fun givenProseAfterAFailedTool_whenTheRunGoesOn_thenTheEarlierCodeReplyIsNotReviewed() {
        val prose = "The build failed: the SDK is missing."
        assertNull(AnswerReview.candidateAfter(null, "B", prose, failureNoted = false))
    }

    @Test
    fun givenProseWithoutAFailure_whenTheRunGoesOn_thenTheEarlierCodeReplyStaysUnderReview() {
        val prose = "That should do it."
        assertEquals("A", AnswerReview.candidateAfter("A", "B", prose, failureNoted = false))
    }

    @Test
    fun givenALaterReviewedCodeReply_whenTheRunGoesOn_thenItReplacesTheEarlierOne() {
        assertEquals("B", AnswerReview.candidateAfter("A", "B", draft, failureNoted = false))
    }
}
