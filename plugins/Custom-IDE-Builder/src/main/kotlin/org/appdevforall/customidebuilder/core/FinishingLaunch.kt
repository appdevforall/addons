package org.appdevforall.customidebuilder.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Launches [block] in [scope] and runs [finish] exactly once when it ends, however it ends.
 *
 * A job cancelled before its body starts never runs the body, so a `finally` inside it never runs
 * either. [finish] therefore runs in the body's own `finally` when the body ran, and otherwise
 * through [post] from the job's completion handler, which may run on whichever thread cancelled it.
 */
fun launchFinishing(
    scope: CoroutineScope,
    post: (() -> Unit) -> Unit,
    finish: () -> Unit,
    block: suspend CoroutineScope.() -> Unit,
): Job {
    val ran = AtomicBoolean(false)
    val job = scope.launch {
        ran.set(true)
        try {
            block()
        } finally {
            finish()
        }
    }
    job.invokeOnCompletion { if (!ran.get()) post(finish) }
    return job
}
