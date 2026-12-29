package com.appdevforall.python.plugin

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class HostCommandsTest {

    @Test
    fun aCancelledWaitCancelsTheCommand() = runBlocking {
        var cancelled = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            HostCommands.awaitOrCancel<Unit>({ awaitCancellation() }, { cancelled = true })
        }
        job.cancel()
        job.join()
        assertTrue(cancelled)
    }

    @Test
    fun aCommandThatEndsIsNotCancelled() = runBlocking {
        var cancelled = false
        val result = HostCommands.awaitOrCancel({ "done" }, { cancelled = true })
        assertEquals("done", result)
        assertFalse(cancelled)
    }

    @Test
    fun aFailedWaitIsNotACancellation() = runBlocking {
        var cancelled = false
        val error = runCatching {
            HostCommands.awaitOrCancel<Unit>({ throw IOException("lost") }, { cancelled = true })
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertFalse(cancelled)
    }
}
