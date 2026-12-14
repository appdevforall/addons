package org.appdevforall.codeonthego.plugins.aiagentopenai.errors

import java.io.IOException

/**
 * A non-2xx answer from an OpenAI-compatible server.
 *
 * The status and the body are fields rather than something a reader digs back out of the message:
 * the settings pane's verdict, the retry-without-a-rejected-parameter recovery and the
 * transient-failure retry all need the status, and reading it out of formatted text made the
 * wording of a log line a cross-module contract that a reword would silently break.
 *
 * @param statusCode the HTTP status the server answered with
 * @param body the server's error body; never shown to the user unfiltered
 * @param retryAfterSeconds the `retry-after` header in seconds, when the server sent one
 */
class OpenAiHttpException(
    val statusCode: Int,
    val body: String,
    val retryAfterSeconds: Long? = null,
) : IOException("OpenAI HTTP $statusCode: $body")
