package com.itsaky.androidide.plugins.aiagentgemini.backend

import com.itsaky.androidide.plugins.aiagentgemini.errors.GeminiHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal object TransientRetry {
    const val MAX_RETRIES = 2

    private val RETRYABLE_STATUSES = setOf(408, 429, 500, 502, 503, 504)

    private const val BASE_DELAY_MS = 1_000L

    private const val MAX_DELAY_SECONDS = 60L

    suspend fun <T> run(
        onRetry: (error: GeminiHttpException, retry: Int, waitMs: Long) -> Unit = { _, _, _ -> },
        sleep: suspend (Long) -> Unit = { delay(it) },
        attempt: suspend () -> T,
    ): T {
        var retries = 0
        while (true) {
            try {
                return attempt()
            } catch (e: CancellationException) {
                throw e
            } catch (e: GeminiHttpException) {
                val wait = delayMs(e, retries) ?: throw e
                retries++
                onRetry(e, retries, wait)
                sleep(wait)
            }
        }
    }

    fun delayMs(error: GeminiHttpException, retriesSoFar: Int): Long? {
        if (retriesSoFar >= MAX_RETRIES) return null
        if (error.statusCode !in RETRYABLE_STATUSES) return null
        if (error.statusCode == 429 && GeminiHttpException.spentDailyQuota(error.body)) return null
        val asked = error.retryAfterSeconds?.takeIf { it >= 0 }
            ?: return BASE_DELAY_MS shl retriesSoFar
        return if (asked <= MAX_DELAY_SECONDS) asked * 1_000L else null
    }
}
