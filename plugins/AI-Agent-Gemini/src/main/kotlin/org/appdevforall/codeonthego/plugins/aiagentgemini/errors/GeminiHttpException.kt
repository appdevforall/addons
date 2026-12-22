package org.appdevforall.codeonthego.plugins.aiagentgemini.errors

import org.json.JSONObject
import java.io.IOException
import kotlin.math.ceil

/**
 * A non-2xx answer from the Generative Language API.
 *
 * The message keeps the `Gemini HTTP <code>: <body>` shape that [GeminiErrorFormatter.parse] reads.
 */
class GeminiHttpException(
    val statusCode: Int,
    val body: String,
    val retryAfterSeconds: Long? = null,
) : IOException("Gemini HTTP $statusCode: $body") {

    companion object {

        private const val RETRY_INFO_TYPE = "type.googleapis.com/google.rpc.RetryInfo"
        private const val QUOTA_FAILURE_TYPE = "type.googleapis.com/google.rpc.QuotaFailure"

        /** The wait in seconds, rounded up, that a Gemini error body's `RetryInfo` asks for, or null. */
        fun retryDelaySeconds(body: String): Long? {
            val seconds = details(body, RETRY_INFO_TYPE).firstOrNull()
                ?.optString("retryDelay")?.removeSuffix("s")?.toDoubleOrNull()
            return seconds?.takeIf { it >= 0 }?.let { ceil(it).toLong() }
        }

        /** True when a Gemini error body's `QuotaFailure` names a per-day quota, which no short wait refills. */
        fun spentDailyQuota(body: String): Boolean = details(body, QUOTA_FAILURE_TYPE).any { failure ->
            val violations = failure.optJSONArray("violations") ?: return@any false
            (0 until violations.length()).any { violations.optJSONObject(it)?.optString("quotaId")?.contains("PerDay") == true }
        }

        private fun details(body: String, type: String): List<JSONObject> {
            val details = runCatching {
                JSONObject(body).optJSONObject("error")?.optJSONArray("details")
            }.getOrNull() ?: return emptyList()
            return (0 until details.length()).mapNotNull { details.optJSONObject(it) }
                .filter { it.optString("@type") == type }
        }
    }
}
