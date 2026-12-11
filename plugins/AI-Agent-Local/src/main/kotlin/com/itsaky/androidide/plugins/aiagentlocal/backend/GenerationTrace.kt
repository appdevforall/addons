package com.itsaky.androidide.plugins.aiagentlocal.backend

import android.content.Context
import android.util.Log
import com.itsaky.androidide.plugins.aiagentlocal.logging.LOG_PREFIX
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/**
 * Reports how fast each reply was written, and on request keeps the exact request for replay.
 *
 * One line per reply under `AiAgentLocal.GenerationTrace`: the wait for the first token, which is
 * the prompt being read, and the rate the rest was written at. The two are told apart because they
 * are fixed by different things, and a slow reply names which.
 */
internal object GenerationTrace {

    private const val TAG = "$LOG_PREFIX.GenerationTrace"

    /** Where [record] writes requests while capture is on, under the app's files directory. */
    private const val CAPTURE_DIR = "local-ai-capture"

    private val captured = AtomicInteger()

    /**
     * Logs one reply's timings. With `adb shell setprop log.tag.AiAgentLocal.GenerationTrace VERBOSE`
     * it also writes the prompt, grammar and reply to a file, so a benchmark can replay the request.
     *
     * @param firstTokenMs time from the request to the first token.
     * @param totalMs time from the request to the last token.
     */
    fun record(
        context: Context,
        prompt: String,
        grammar: String?,
        maxTokens: Int,
        reply: String,
        tokens: Int,
        firstTokenMs: Long,
        totalMs: Long,
    ) {
        val writeMs = totalMs - firstTokenMs
        // The first token arrives with the wait, so the rate is over the tokens that follow it.
        val tokensPerSecond = if (tokens > 1 && writeMs > 0) (tokens - 1) * 1000.0 / writeMs else 0.0
        Log.i(
            TAG,
            "promptChars=${prompt.length} tokens=$tokens firstTokenMs=$firstTokenMs writeMs=$writeMs " +
                "tokensPerSecond=${"%.2f".format(tokensPerSecond)} grammar=${grammar != null}",
        )
        if (!Log.isLoggable(TAG, Log.VERBOSE)) return
        try {
            val dir = File(context.filesDir, CAPTURE_DIR).apply { mkdirs() }
            val request = JSONObject()
                .put("prompt", prompt)
                .put("grammar", grammar ?: JSONObject.NULL)
                .put("maxTokens", maxTokens)
                .put("reply", reply)
                .put("tokens", tokens)
                .put("firstTokenMs", firstTokenMs)
                .put("totalMs", totalMs)
            File(dir, "%04d.json".format(captured.incrementAndGet())).writeText(request.toString())
        } catch (e: Exception) {
            Log.w(TAG, "Could not capture the request", e)
        }
    }
}
