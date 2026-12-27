package org.appdevforall.codeonthego.plugins.aiagentclaude.backend

import org.appdevforall.codeonthego.plugins.aiagentclaude.errors.ClaudeHttpException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

/** The saved call messages, and the one retry on the text path when the API refuses a pairing. */
class CallLedgerTest {

    private val content = JSONArray(
        """[{"type":"tool_use","id":"toolu_a","name":"read_file","input":{}},""" +
            """{"type":"tool_use","id":"toolu_b","name":"read_file","input":{}}]"""
    )

    @Test
    fun givenAMessageWithTwoCalls_whenRecorded_thenEachIdFindsIt() {
        val ledger = CallLedger().apply { record(content) }

        assertSame(content, ledger.content("toolu_a"))
        assertSame(content, ledger.content("toolu_b"))
        assertNull(ledger.content("toolu_c"))
    }

    @Test
    fun givenMoreIdsThanItsCapacity_whenRecorded_thenTheOldestGo() {
        val ledger = CallLedger(capacity = 1).apply { record(content) }

        assertNull(ledger.content("toolu_a"))
        assertSame(content, ledger.content("toolu_b"))
    }

    @Test
    fun givenAPairedRequestTheApiRefuses_whenSent_thenItIsSentOnceMoreAsText() = runBlocking {
        val sent = mutableListOf<Boolean>()
        val refusals = mutableListOf<Exception>()

        val result = CallLedger.pairedOrText(paired = true, onFallback = { refusals += it }) { useLedger ->
            sent += useLedger
            if (useLedger) throw ClaudeHttpException(400, """{"error":{"message":"tool_use ids were found without tool_result blocks"}}""")
            "answer"
        }

        assertEquals("answer", result)
        assertEquals(listOf(true, false), sent)
        assertEquals(1, refusals.size)
    }

    @Test
    fun givenAThinkingBlockRefused_whenSent_thenItIsSentOnceMoreAsText() = runBlocking {
        val sent = mutableListOf<Boolean>()

        CallLedger.pairedOrText(paired = true, onFallback = {}) { useLedger ->
            sent += useLedger
            if (useLedger) throw ClaudeHttpException(400, "messages.1.content.0: thinking block is bound to a different conversation")
        }

        assertEquals(listOf(true, false), sent)
    }

    @Test
    fun givenA400WhoseBodyNamesNoBlock_whenSent_thenItIsSentOnceMoreAsText() = runBlocking {
        // The prefix-check refusal need not name thinking, tool_use or tool_result.
        val sent = mutableListOf<Boolean>()

        val result = CallLedger.pairedOrText(paired = true, onFallback = {}) { useLedger ->
            sent += useLedger
            if (useLedger) throw ClaudeHttpException(400, "messages.3.content.0: bound to a different conversation")
            "answer"
        }

        assertEquals("answer", result)
        assertEquals(listOf(true, false), sent)
    }

    @Test
    fun givenANon400Failure_whenSent_thenItIsNotRetriedAsText() {
        val sent = mutableListOf<Boolean>()

        assertThrows(ClaudeHttpException::class.java) {
            runBlocking {
                CallLedger.pairedOrText(paired = true, onFallback = {}) { useLedger ->
                    sent += useLedger
                    throw ClaudeHttpException(529, "overloaded")
                }
            }
        }
        assertEquals(listOf(true), sent)
    }

    @Test
    fun givenTheTextRequestRefusedToo_whenSent_thenTheSecondFailureIsTheTurns() {
        val sent = mutableListOf<Boolean>()

        assertThrows(ClaudeHttpException::class.java) {
            runBlocking {
                CallLedger.pairedOrText(paired = true, onFallback = {}) { useLedger ->
                    sent += useLedger
                    throw ClaudeHttpException(400, "tool_result without tool_use")
                }
            }
        }
        assertEquals(listOf(true, false), sent)
    }

    @Test
    fun givenARequestThatPairedNothing_whenRefused_thenItIsNotSentAgain() {
        val sent = mutableListOf<Boolean>()

        assertThrows(ClaudeHttpException::class.java) {
            runBlocking {
                CallLedger.pairedOrText(paired = false, onFallback = {}) { useLedger ->
                    sent += useLedger
                    throw ClaudeHttpException(400, "tool_use")
                }
            }
        }
        assertEquals(listOf(false), sent)
    }
}
