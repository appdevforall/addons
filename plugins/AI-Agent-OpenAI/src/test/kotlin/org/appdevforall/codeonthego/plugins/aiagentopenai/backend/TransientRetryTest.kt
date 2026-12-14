package org.appdevforall.codeonthego.plugins.aiagentopenai.backend

import org.appdevforall.codeonthego.plugins.aiagentopenai.errors.OpenAiHttpException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.time.Instant

class TransientRetryTest {
    private fun status(code: Int, retryAfter: Long? = null, body: String = "{}") =
        OpenAiHttpException(code, body, retryAfter)

    @Test
    fun givenARateLimit_whenFirstSeen_thenItIsRetriedAfterTheBaseDelay() {
        assertEquals(1_000L, TransientRetry.delayMs(status(429), retriesSoFar = 0))
    }

    @Test
    fun givenRepeatedFailures_whenRetried_thenTheDelayDoubles() {
        assertEquals(2_000L, TransientRetry.delayMs(status(503), retriesSoFar = 1))
    }

    @Test
    fun givenTheRetryBudgetIsSpent_whenItFailsAgain_thenItGivesUp() {
        assertNull(TransientRetry.delayMs(status(429), retriesSoFar = TransientRetry.MAX_RETRIES))
    }

    @Test
    fun givenARetryAfterWithinAMinute_whenRetried_thenThatWaitIsUsed() {
        assertEquals(7_000L, TransientRetry.delayMs(status(429, retryAfter = 7), retriesSoFar = 0))
        assertEquals(60_000L, TransientRetry.delayMs(status(429, retryAfter = 60), retriesSoFar = 0))
    }

    @Test
    fun givenARetryAfterLongerThanAMinute_whenSeen_thenItIsReportedAtOnce() {
        assertNull(TransientRetry.delayMs(status(429, retryAfter = 3_600), retriesSoFar = 0))
    }

    @Test
    fun givenARetryAfterTooLargeToCountInMilliseconds_whenSeen_thenItIsReportedAtOnce() {
        assertNull(TransientRetry.delayMs(status(429, retryAfter = Long.MAX_VALUE), retriesSoFar = 0))
    }

    @Test
    fun givenANegativeRetryAfter_whenSeen_thenTheBaseDelayIsUsed() {
        assertEquals(1_000L, TransientRetry.delayMs(status(429, retryAfter = -5), retriesSoFar = 0))
    }

    @Test
    fun givenARateLimitAboutCredit_whenSeen_thenItIsNotRetried() {
        val body = """{"error":{"message":"You exceeded your current quota","code":"insufficient_quota"}}"""
        assertNull(TransientRetry.delayMs(status(429, body = body), retriesSoFar = 0))
    }

    @Test
    fun givenAFailureAboutTheRequestOrKey_whenSeen_thenItIsNotRetried() {
        listOf(400, 401, 402, 403, 404).forEach { code ->
            assertNull("$code must not retry", TransientRetry.delayMs(status(code), retriesSoFar = 0))
        }
    }

    @Test
    fun givenARateLimitThatClears_whenRun_thenItIsRetriedAndSucceeds() {
        var attempts = 0
        val waits = mutableListOf<Long>()
        val announced = mutableListOf<Int>()

        val result = runBlocking {
            TransientRetry.run(onRetry = { _, retry, _ -> announced += retry }, sleep = { waits += it }) {
                attempts++
                if (attempts < 3) throw status(429)
                "ok"
            }
        }

        assertEquals("ok", result)
        assertEquals(listOf(1_000L, 2_000L), waits)
        assertEquals(listOf(1, 2), announced)
    }

    @Test
    fun givenARateLimitThatPersists_whenRun_thenTheLastFailureReachesTheCaller() {
        var attempts = 0
        val thrown = assertThrows(OpenAiHttpException::class.java) {
            runBlocking {
                TransientRetry.run(sleep = {}) {
                    attempts++
                    throw status(429)
                }
            }
        }
        assertEquals(1 + TransientRetry.MAX_RETRIES, attempts)
        assertEquals(429, thrown.statusCode)
    }

    @Test
    fun givenNoHttpAnswer_whenRun_thenItIsNotRetried() {
        var attempts = 0
        assertThrows(IOException::class.java) {
            runBlocking {
                TransientRetry.run(sleep = {}) {
                    attempts++
                    throw IOException("Connection refused")
                }
            }
        }
        assertEquals(1, attempts)
    }

    @Test
    fun givenARetryAfterInSeconds_whenParsed_thenThoseSecondsAreTheWait() {
        assertEquals(7L, TransientRetry.retryAfterSeconds(" 7 "))
    }

    @Test
    fun givenARetryAfterAsADate_whenParsed_thenTheTimeUntilItIsTheWait() {
        val now = Instant.parse("2026-12-11T10:00:00Z")
        assertEquals(37L, TransientRetry.retryAfterSeconds("Fri, 11 Dec 2026 10:00:37 GMT", now))
        assertEquals(0L, TransientRetry.retryAfterSeconds("Fri, 11 Dec 2026 09:59:00 GMT", now))
    }

    @Test
    fun givenNoUsableRetryAfter_whenParsed_thenThereIsNoWait() {
        assertNull(TransientRetry.retryAfterSeconds(null))
        assertNull(TransientRetry.retryAfterSeconds(""))
        assertNull(TransientRetry.retryAfterSeconds("soon"))
    }
}
