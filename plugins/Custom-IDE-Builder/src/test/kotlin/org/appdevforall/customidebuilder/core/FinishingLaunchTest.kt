package org.appdevforall.customidebuilder.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class FinishingLaunchTest {
    /** Runs dispatched tasks only when asked, like a main thread that has not got to them yet. */
    private class HeldTasks : Executor {
        private val tasks = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    private val held = HeldTasks()
    private val scope = CoroutineScope(SupervisorJob() + held.asCoroutineDispatcher() + CoroutineExceptionHandler { _, _ -> })
    private val posted = ArrayList<() -> Unit>()
    private var finished = 0

    private fun runPosted() {
        posted.toList().also { posted.clear() }.forEach { it() }
    }

    @Test
    fun aJobCancelledBeforeItStartsStillFinishesOnce() {
        var bodyRan = false
        val job = launchFinishing(scope, { posted.add(it) }, { finished++ }) { bodyRan = true }

        job.cancel()
        held.runAll()
        // The completion handler can run on the cancelling thread, so finish waits for post.
        assertEquals(0, finished)
        runPosted()

        assertFalse(bodyRan)
        assertEquals(1, finished)
    }

    @Test
    fun aJobThatRunsFinishesOnceInItsBodyAndPostsNothing() {
        var bodyRan = false
        launchFinishing(scope, { posted.add(it) }, { finished++ }) { bodyRan = true }

        held.runAll()

        assertTrue(bodyRan)
        assertTrue(posted.isEmpty())
        assertEquals(1, finished)
    }

    @Test
    fun aJobCancelledWhileItRunsFinishesOnce() {
        val never = CompletableDeferred<Unit>()
        val job = launchFinishing(scope, { posted.add(it) }, { finished++ }) { never.await() }
        held.runAll()
        assertEquals(0, finished)

        job.cancel()
        held.runAll()
        runPosted()

        assertEquals(1, finished)
    }

    @Test
    fun aJobThatFailsFinishesOnce() {
        launchFinishing(scope, { posted.add(it) }, { finished++ }) { throw IllegalStateException("boom") }

        held.runAll()
        runPosted()

        assertEquals(1, finished)
    }
}
