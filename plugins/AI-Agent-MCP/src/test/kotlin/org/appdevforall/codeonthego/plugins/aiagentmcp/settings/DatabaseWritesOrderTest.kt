package org.appdevforall.codeonthego.plugins.aiagentmcp.settings

import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.aiagentmcp.plugin.McpPlugin
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.FakeSharedPreferences
import io.mockk.every
import io.mockk.mockk
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The database-writes switch ends up where the user left it (ADFA-7300).
 *
 * Each tap saved on its own coroutine on [Dispatchers.IO], a pool, so a tap's commit could land
 * after the next tap's: on then off stored on. And the store read the old value, committed, and on
 * failure wrote the old value back in three separate steps, so a failed save on one thread put back
 * a value another thread had just stored.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DatabaseWritesOrderTest {

    private companion object {
        /** How long the first commit is held open, long enough for the second to overtake it. */
        const val HOLD_MS = 300L

        const val TIMEOUT_MS = 10_000L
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
        assertFalse(viewModel.allowDatabaseWrites.value)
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
}
