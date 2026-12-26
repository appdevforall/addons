package org.appdevforall.codeonthego.plugins.aicore.managers

import android.content.SharedPreferences
import kotlinx.coroutines.delay

/**
 * Spaces the agent's requests so that no more than the user's limit start in any one minute.
 *
 * Each request reserves the earliest start that keeps every 60-second window at or under the
 * limit, then waits for it. Reservations are handed out in the order requests ask, so queued
 * requests go in that order. A wait that is cancelled gives its reservation back.
 *
 * @param limitPerMinute the limit, read on every request; 0 or less means no limit.
 * @param now a monotonic clock, in milliseconds.
 */
class RequestRateLimiter(
    private val limitPerMinute: () -> Int,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val starts = ArrayDeque<Long>()

    /**
     * Suspends until a request may be sent without passing the limit.
     *
     * @param onWait called before waiting, with the wait in milliseconds; not called when the
     *   request may go at once.
     */
    suspend fun awaitTurn(onWait: suspend (waitMillis: Long) -> Unit = {}) {
        val start = reserve()
        val wait = start - now()
        if (wait <= 0) return
        try {
            onWait(wait)
            delay(wait)
        } catch (e: Throwable) {
            release(start)
            throw e
        }
    }

    @Synchronized
    private fun reserve(): Long {
        val time = now()
        while (starts.isNotEmpty() && starts.first() <= time - WINDOW_MILLIS) starts.removeFirst()
        val limit = limitPerMinute()
        val start =
            if (limit <= 0 || starts.size < limit) time
            else maxOf(time, starts[starts.size - limit] + WINDOW_MILLIS)
        starts.addLast(start)
        return start
    }

    @Synchronized
    private fun release(start: Long) {
        val index = starts.lastIndexOf(start)
        if (index >= 0) starts.removeAt(index)
    }

    companion object {
        private const val WINDOW_MILLIS = 60_000L

        /** Key of the requests-per-minute limit in the agent's settings file; absent means no limit. */
        const val PREFERENCE_KEY = "requests_per_minute"

        /**
         * Reads the limit the user set.
         *
         * @param prefs the agent's settings, or null when they cannot be reached.
         * @return the limit, or 0 for none.
         */
        fun limitFrom(prefs: SharedPreferences?): Int = prefs?.getInt(PREFERENCE_KEY, 0) ?: 0
    }
}
