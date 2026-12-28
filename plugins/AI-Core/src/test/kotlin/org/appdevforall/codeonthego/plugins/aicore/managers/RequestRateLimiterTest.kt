package org.appdevforall.codeonthego.plugins.aicore.managers

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RequestRateLimiterTest {

    @Test
    fun `with no limit set, requests never wait`() = runTest {
        val limiter = RequestRateLimiter({ 0 }) { currentTime }
        val waits = mutableListOf<Long>()

        repeat(20) { limiter.awaitTurn { waits += it } }

        assertTrue(waits.isEmpty())
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a request past the limit waits until the oldest one is a minute old`() = runTest {
        val limiter = RequestRateLimiter({ 2 }) { currentTime }
        val waits = mutableListOf<Long>()

        limiter.awaitTurn { waits += it }
        advanceTimeBy(10_000)
        limiter.awaitTurn { waits += it }
        limiter.awaitTurn { waits += it }

        assertEquals(listOf(50_000L), waits)
        assertEquals(60_000L, currentTime)
    }

    @Test
    fun `requests that arrive together keep the limit in every minute`() = runTest {
        val limiter = RequestRateLimiter({ 2 }) { currentTime }
        val startedAt = mutableListOf<Long>()

        List(5) { launch { limiter.awaitTurn(); startedAt += currentTime } }.joinAll()

        assertEquals(listOf(0L, 0L, 60_000L, 60_000L, 120_000L), startedAt)
    }

    @Test
    fun `requests spread over more than a minute do not wait`() = runTest {
        val limiter = RequestRateLimiter({ 1 }) { currentTime }
        val waits = mutableListOf<Long>()

        repeat(3) {
            limiter.awaitTurn { waits += it }
            advanceTimeBy(60_000)
        }

        assertTrue(waits.isEmpty())
    }

    @Test
    fun `a stopped wait gives its turn back`() = runTest {
        val limiter = RequestRateLimiter({ 1 }) { currentTime }
        limiter.awaitTurn()
        val stopped = launch { limiter.awaitTurn() }
        advanceTimeBy(1_000)
        stopped.cancelAndJoin()
        advanceTimeBy(59_000)
        val waits = mutableListOf<Long>()

        limiter.awaitTurn { waits += it }

        assertTrue(waits.isEmpty())
        assertEquals(60_000L, currentTime)
    }
}
