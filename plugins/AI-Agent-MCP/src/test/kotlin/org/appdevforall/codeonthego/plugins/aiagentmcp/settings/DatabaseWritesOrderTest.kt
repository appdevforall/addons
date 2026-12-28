package org.appdevforall.codeonthego.plugins.aiagentmcp.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.aiagentmcp.plugin.McpPlugin
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.FakeSharedPreferences
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The database-writes switch ends up where the user left it (ADFA-7300).
 *
 * Each tap saved on its own coroutine on [Dispatchers.IO], a pool, so a tap's commit could land
 * after the next tap's: on then off stored on. And the store read the old value, committed, and on
 * failure wrote the old value back in three separate steps, so a failed save on one thread put back
 * a value another thread had just stored. A read between a failed commit and its rollback saw the
 * value that was never stored; leaving the screen dropped a tap still waiting for the save before
 * it; a failure reported while no view collected was lost; and returning to the screen read the
 * switch on the main thread, under the lock a slow save held.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DatabaseWritesOrderTest {

    private companion object {
        /** How long the first commit is held open, long enough for the second to overtake it. */
        const val HOLD_MS = 300L

        const val TIMEOUT_MS = 10_000L

        /** McpServerStore's preference key for the switch. */
        const val SWITCH_KEY = "allowDatabaseWrites"
    }

    private val prefs = FakeSharedPreferences()
    private lateinit var plugin: McpPlugin

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val context = mockk<PluginContext>(relaxed = true)
        every { context.getPluginSharedPreferences(any()) } returns prefs
        plugin = McpPlugin().also { it.initialize(context) }
    }

    @After
    fun tearDown() {
        prefs.onCommit = null
        plugin.dispose()
        Dispatchers.resetMain()
    }

    @Test
    fun `taps saved on then off store off, though the first save is slower`() {
        prefs.onCommit = { puts ->
            // Holds the save of "on" open, as a slow disk does; "off" is not held.
            if (puts.values.contains(true)) Thread.sleep(HOLD_MS)
            true
        }
        val viewModel = McpSettingsViewModel { null }

        val on = viewModel.setAllowDatabaseWrites(true)
        val off = viewModel.setAllowDatabaseWrites(false)
        runBlocking { withTimeout(TIMEOUT_MS) { on.join(); off.join() } }

        assertFalse("the switch was left off, but on was stored", McpServerStore.allowDatabaseWrites())
        assertEquals(false, viewModel.allowDatabaseWrites.value)
    }

    @Test
    fun `a failed save does not put back the value another thread just stored`() {
        prefs.onCommit = { puts ->
            // The first thread's commit is held open and then fails; the rollback follows it.
            if (Thread.currentThread().name == "failing" && puts.values.contains(true)) {
                Thread.sleep(HOLD_MS)
                false
            } else {
                true
            }
        }

        var failed: Boolean? = null
        val failing = thread(name = "failing") { failed = McpServerStore.setAllowDatabaseWrites(true) }
        Thread.sleep(HOLD_MS / 3)
        val stored = McpServerStore.setAllowDatabaseWrites(true)
        failing.join(TIMEOUT_MS)

        assertEquals(false, failed)
        assertTrue("the second save reported success", stored)
        assertTrue(
            "a failed save put back the value from before another thread's successful save",
            McpServerStore.allowDatabaseWrites(),
        )
    }

    @Test
    fun `a read during a failed save waits for its rollback`() {
        val rollingBack = CountDownLatch(1)
        val release = CountDownLatch(1)
        prefs.onCommit = { puts ->
            when (puts[SWITCH_KEY]) {
                true -> false // The save of on fails, its value left in memory...
                false -> {
                    // ...and the rollback is held open, so a read can land before it.
                    rollingBack.countDown()
                    release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    true
                }
                else -> true
            }
        }

        var failed: Boolean? = null
        val failing = thread { failed = McpServerStore.setAllowDatabaseWrites(true) }
        assertTrue(rollingBack.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        var read: Boolean? = null
        val reader = thread { read = McpServerStore.allowDatabaseWrites() }
        try {
            // Without the lock the read finishes here, with the value that was never stored.
            assertTrue("the read did not wait for the rollback", waitsAtMonitor(reader))
        } finally {
            // Also when the assertion fails, so the rollback is not left waiting.
            release.countDown()
        }
        reader.join(TIMEOUT_MS)
        failing.join(TIMEOUT_MS)

        assertEquals(false, failed)
        assertEquals("a read during a failed save saw its unstored value", false, read)
    }

    @Test
    fun `returning to the screen during a save does not wait for it`() {
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        prefs.onCommit = { puts ->
            // The save of on is held open, as a slow disk does, holding the store's lock.
            if (puts[SWITCH_KEY] == true) {
                holding.countDown()
                release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
            true
        }
        val viewModel = McpSettingsViewModel { null }

        val saving = thread { McpServerStore.setAllowDatabaseWrites(true) }
        try {
            assertTrue(holding.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            // The fragment's onResume, on the main thread. Reading the switch there waits for the commit.
            val resuming = thread { viewModel.reload() }
            resuming.join(TIMEOUT_MS / 2)
            assertFalse("reload() waited for the save holding the store's lock", resuming.isAlive)
        } finally {
            release.countDown()
        }
        saving.join(TIMEOUT_MS)

        // The read, off the main thread, still comes in once the save is done.
        val shown = runBlocking {
            withTimeoutOrNull(TIMEOUT_MS) { viewModel.allowDatabaseWrites.first { it != null } }
        }
        assertEquals(true, shown)
    }

    @Test
    fun `a tap waiting behind a slower save is still stored after the screen closes`() {
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        prefs.onCommit = { puts ->
            // The save of on is held open until the screen has closed.
            if (puts.values.contains(true)) {
                holding.countDown()
                release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
            true
        }
        val store = ViewModelStore()
        val viewModel = ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = McpSettingsViewModel { null } as T
        })[McpSettingsViewModel::class.java]

        val on = viewModel.setAllowDatabaseWrites(true)
        assertTrue(holding.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        val off = viewModel.setAllowDatabaseWrites(false)
        store.clear() // Leaving the screen, which cancels the view model's scope.
        release.countDown()
        runBlocking { withTimeout(TIMEOUT_MS) { on.join(); off.join() } }

        assertFalse("leaving the screen dropped the tap that turned it off", McpServerStore.allowDatabaseWrites())
    }

    @Test
    fun `a failure while no view collects reaches the next view, once`() {
        prefs.failCommits = true
        val viewModel = McpSettingsViewModel { null }

        runBlocking {
            // Nothing collects while the save fails, as between a rotation's old view and its new one.
            withTimeout(TIMEOUT_MS) { viewModel.setAllowDatabaseWrites(true).join() }

            assertNotNull(
                "the failure was dropped while no view collected",
                withTimeoutOrNull(TIMEOUT_MS) { viewModel.writesNotSaved.first() },
            )
            assertNull(
                "a failure already shown came again",
                withTimeoutOrNull(HOLD_MS) { viewModel.writesNotSaved.first() },
            )
        }
    }

    /**
     * Whether [reader] comes to wait at a monitor and is still waiting [HOLD_MS] later. A read
     * without the store's lock finishes instead. The fake preferences take no monitor of their own,
     * so the one it waits at is the store's lock, which the held save owns.
     */
    private fun waitsAtMonitor(reader: Thread): Boolean {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (reader.state != Thread.State.BLOCKED) {
            if (!reader.isAlive || System.currentTimeMillis() > deadline) return false
            Thread.sleep(1)
        }
        Thread.sleep(HOLD_MS)
        return reader.state == Thread.State.BLOCKED
    }
}
