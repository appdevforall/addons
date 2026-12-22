package org.appdevforall.codeonthego.plugins.aiagentopenai.backend

import org.appdevforall.codeonthego.plugins.aiagentopenai.errors.OpenAiErrorFormatter
import org.appdevforall.codeonthego.plugins.aiagentopenai.errors.OpenAiHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal object TransientRetry {
    const val MAX_RETRIES = 2

    private val RETRYABLE_STATUSES = setOf(408, 429, 500, 502, 503, 504)

    private const val BASE_DELAY_MS = 1_000L

    private const val MAX_DELAY_SECONDS = 60L

    suspend fun <T> run(
        onRetry: (error: OpenAiHttpException, retry: Int, waitMs: Long) -> Unit = { _, _, _ -> },
        sleep: suspend (Long) -> Unit = { delay(it) },
        attempt: suspend () -> T,
    ): T {
        var retries = 0
        while (true) {
            try {
                return attempt()
            } catch (e: CancellationException) {
                throw e
            } catch (e: OpenAiHttpException) {
                val wait = delayMs(e, retries) ?: throw e
                retries++
                onRetry(e, retries, wait)
                sleep(wait)
            }
        }
    }

    fun delayMs(error: OpenAiHttpException, retriesSoFar: Int): Long? {
        if (retriesSoFar >= MAX_RETRIES) return null
        if (error.statusCode !in RETRYABLE_STATUSES) return null
        if (error.statusCode == 429 && with(OpenAiErrorFormatter) { parse(error.message).mentionsBilling() }) {
            return null
        }
        val asked = error.retryAfterSeconds?.takeIf { it >= 0 }
            ?: return BASE_DELAY_MS shl retriesSoFar
        return if (asked <= MAX_DELAY_SECONDS) asked * 1_000L else null
    }

    fun retryAfterSeconds(header: String?, now: Instant = Instant.now()): Long? {
        val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        value.toLongOrNull()?.let { return it }
        val date = runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME) }.getOrNull()
            ?: return null
        val millis = Duration.between(now, date.toInstant()).toMillis()
        return (millis + 999).floorDiv(1_000L).coerceAtLeast(0L)
    }
}
