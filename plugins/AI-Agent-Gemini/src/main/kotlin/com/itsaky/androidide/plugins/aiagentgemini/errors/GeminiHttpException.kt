package com.itsaky.androidide.plugins.aiagentgemini.errors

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

        /** The wait in seconds, rounded up, that a Gemini error body's `RetryInfo` asks for, or null. */
        fun retryDelaySeconds(body: String): Long? {
            val details = runCatching {
                JSONObject(body).optJSONObject("error")?.optJSONArray("details")
            }.getOrNull() ?: return null
            for (i in 0 until details.length()) {
                val detail = details.optJSONObject(i) ?: continue
                if (detail.optString("@type") != RETRY_INFO_TYPE) continue
                val seconds = detail.optString("retryDelay").removeSuffix("s").toDoubleOrNull()
                return seconds?.takeIf { it >= 0 }?.let { ceil(it).toLong() }
            }
            return null
        }
    }
}
