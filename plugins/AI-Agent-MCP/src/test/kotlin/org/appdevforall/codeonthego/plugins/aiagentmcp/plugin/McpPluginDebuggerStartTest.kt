package org.appdevforall.codeonthego.plugins.aiagentmcp.plugin

import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.aiagentmcp.debugger.AutomaticServers
import org.appdevforall.codeonthego.plugins.aiagentmcp.testing.FakeSharedPreferences
import org.appdevforall.codeonthego.plugins.services.DebuggerEndpoint
import org.appdevforall.codeonthego.plugins.services.DebuggerEndpointService
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * An activation that ends during the host's blocking first read of the debugger endpoints must
 * leave no source behind: nothing removes it after [McpPlugin.deactivate]. Nor does the read add
 * or remove a listener: [McpPlugin.activate] owns that, so a late read cannot take away the
 * listener of the activation that replaced its own.
 */
class McpPluginDebuggerStartTest {

    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private lateinit var plugin: McpPlugin
    private val active = AtomicBoolean(true)
    private var worker: Thread? = null

    @Before
    fun setUp() {
        AutomaticServers.install(null)
        val endpoint = mockk<DebuggerEndpoint> {
            every { applicationId } returns "com.example.app"
            every { port } returns 4000
            every { token } returns "t1"
        }
        val service = mockk<DebuggerEndpointService> {
            every { endpoints } answers {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                listOf(endpoint)
            }
        }
        val context = mockk<PluginContext>(relaxed = true)
        every { context.getPluginSharedPreferences(any()) } returns FakeSharedPreferences()
        every { context.services.get(DebuggerEndpointService::class.java) } returns service
        plugin = McpPlugin().also { it.initialize(context) }
    }

    @After
    fun tearDown() {
        // Also reached when an assertion fails before the test ends the activation itself, so the
        // worker never runs on during or after teardown.
        active.set(false)
        release.countDown()
        worker?.join(10_000)
        plugin.dispose()
        AutomaticServers.install(null)
    }

    @Test
    fun `an activation that ends during the first read installs nothing and touches no listener`() {
        val listeners = AutomaticServers.endpointListenerCount
        val start = Thread { plugin.startDebuggerEntry { active.get() } }.also { worker = it; it.start() }
        assertTrue("the read never started", entered.await(10, TimeUnit.SECONDS))

        active.set(false)
        release.countDown()
        start.join(10_000)

        assertFalse("the worker did not finish", start.isAlive)
        assertTrue(AutomaticServers.servers().isEmpty())
        assertEquals(listeners, AutomaticServers.endpointListenerCount)
    }

    @Test
    fun `a live activation installs the entry and leaves the listener to activate`() {
        val listeners = AutomaticServers.endpointListenerCount
        release.countDown()
        plugin.startDebuggerEntry { true }

        assertEquals(1, AutomaticServers.servers().size)
        assertEquals(listeners, AutomaticServers.endpointListenerCount)
    }
}
