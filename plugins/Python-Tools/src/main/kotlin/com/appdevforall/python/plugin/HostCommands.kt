package com.appdevforall.python.plugin

import kotlinx.coroutines.CancellationException

/** Waiting for a command the host runs for the plugin. */
internal object HostCommands {
    /**
     * Returns [await]'s result. If the waiting coroutine is cancelled (a newer install, or the plugin turned off),
     * [cancel] runs before the cancellation goes on, so the host stops the command instead of leaving it running.
     */
    suspend fun <T> awaitOrCancel(await: suspend () -> T, cancel: () -> Unit): T = try {
        await()
    } catch (e: CancellationException) {
        cancel()
        throw e
    }
}
