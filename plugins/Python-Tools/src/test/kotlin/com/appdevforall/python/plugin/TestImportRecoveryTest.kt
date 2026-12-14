package com.appdevforall.python.plugin

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TestImportRecoveryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val messages = mutableListOf<String>()
    private val queued = mutableListOf<suspend () -> Unit>()
    private var clock = 0L
    private var probeResult: Boolean? = true
    private var installOutcome: InstallOutcome = InstallOutcome.Success
    private var installs = 0
    private var probes = 0
    private val tracker = TestRecovery.InstallTracker()

    private fun recovery(
        probe: suspend (File, String) -> Boolean? = { _, _ -> probes++; probeResult },
        install: suspend (File) -> InstallOutcome = { installs++; installOutcome },
        launch: (suspend () -> Unit) -> Unit = { queued += it },
    ) = TestImportRecovery(tracker, probe, install, { messages += it }, launch, { ++clock })

    private fun runQueued() {
        while (queued.isNotEmpty()) runBlocking { queued.removeAt(0)() }
    }

    private fun project(requirements: String? = "sympy\n"): File {
        val root = tmp.newFolder()
        if (requirements != null) File(root, "requirements.txt").writeText(requirements)
        return root
    }

    private fun error(module: String = "sympy", test: String = "test_x.py") = CollectionImportError(module, test)

    @Test
    fun finishRunsOnceOnSuccess() {
        val r = recovery()
        var finished = mutableListOf<Boolean>()
        r.installRequirements(project(), "Run tests", error()) { finished += it }
        runQueued()
        assertEquals(listOf(true), finished)
        assertTrue("$messages", messages.contains("Dependencies installed. Tap Run tests again."))
    }

    @Test
    fun finishRunsOnceOnFailure() {
        installOutcome = InstallOutcome.Failure(1, null, "ERROR: Could not open requirements file")
        val finished = mutableListOf<Boolean>()
        recovery().installRequirements(project(), "Run tests", error()) { finished += it }
        runQueued()
        assertEquals(listOf(false), finished)
        assertTrue("$messages", messages.any { it.startsWith("Dependency install failed") })
    }

    @Test
    fun finishRunsOnceAndIsNotInstalledWhenTheProbeIsUnsettled() {
        probeResult = null
        val finished = mutableListOf<Boolean>()
        recovery().installRequirements(project(), "Run tests", error()) { finished += it }
        runQueued()
        assertEquals(listOf(false), finished)
        assertTrue("$messages", messages.contains("Tap Run tests again."))
        assertFalse("$messages", messages.any { it.startsWith("Dependencies installed") })
    }

    @Test
    fun finishRunsOnceWhenCancelledDuringTheInstall() {
        val finished = mutableListOf<Boolean>()
        val scope = CoroutineScope(Job())
        lateinit var job: Job
        val r = recovery(
            install = { awaitCancellation() },
            launch = { block -> job = scope.launch(start = CoroutineStart.ATOMIC) { block() } },
        )
        r.installRequirements(project(), "Run tests", error()) { finished += it }
        job.cancel()
        runBlocking { job.join() }
        assertEquals(listOf(false), finished)
        assertFalse("$messages", messages.any { it.startsWith("Dependencies installed") })
    }

    @Test
    fun finishRunsOnceWhenTheScopeIsCancelledBeforeTheBodyStarts() {
        val finished = mutableListOf<Boolean>()
        val scope = CoroutineScope(Job().apply { cancel() })
        lateinit var job: Job
        val r = recovery(
            install = { awaitCancellation() },
            launch = { block -> job = scope.launch(start = CoroutineStart.ATOMIC) { block() } },
        )
        r.installRequirements(project(), "Run tests", error()) { finished += it }
        runBlocking { job.join() }
        assertEquals(listOf(false), finished)
    }

    @Test
    fun aSecondTapDuringTheInstallIsToldToWait() {
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        r.recover(error(), root, "Run tests")
        assertEquals("Still installing from requirements.txt. Tap Run tests again when it finishes.", messages.last())
        runQueued()
        assertEquals(1, installs)
    }

    @Test
    fun theClaimIsReleasedWhenTheModuleIsNotInstalled() {
        probeResult = false
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals("requirements.txt doesn't install sympy. Add the package that provides it, then tap Run tests again.", messages.last())
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(2, installs)
    }

    @Test
    fun aPassDuringTheInstallSuppressesDependenciesInstalled() {
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        r.passed("Run tests", root)
        runQueued()
        assertFalse("$messages", messages.any { it.startsWith("Dependencies installed") })
    }

    @Test
    fun aPassBeforeTheInstallDoesNotSuppressIt() {
        val r = recovery()
        val root = project()
        r.passed("Run tests", root)
        r.recover(error(), root, "Run tests")
        runQueued()
        assertTrue("$messages", messages.contains("Dependencies installed. Tap Run tests again."))
    }

    @Test
    fun aPassInAnotherProjectDoesNotSuppressIt() {
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        r.passed("Run tests", project())
        runQueued()
        assertTrue("$messages", messages.contains("Dependencies installed. Tap Run tests again."))
    }

    @Test
    fun aProjectSwitchUsesTheRootCapturedAtStart() {
        val a = tmp.newFolder()
        val b = tmp.newFolder()
        val r = recovery()
        r.started("python.test", a)
        assertEquals(a, r.ended("python.test", b))
        // Entry removed on completion: no stale root afterwards.
        assertEquals(b, r.ended("python.test", b))
    }

    @Test
    fun aProjectHoldingTheModuleNeverInstalls() {
        val root = project()
        File(root, "app").mkdir()
        File(root, "app/__init__.py").writeText("")
        recovery().recover(error("app.models"), root, "Run tests")
        runQueued()
        assertEquals(0, installs)
        assertEquals(listOf("Can't import app.models: app/models.py is missing."), messages)
    }

    @Test
    fun aRenamedMainInstallsThenGetsBothCauses() {
        probeResult = false
        recovery().recover(error("main", "test_main.py"), project("flask\n"), "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Can't import main. If main is your own file, check its name; if it's a package, add it to requirements.txt.", messages.last())
    }

    @Test
    fun noRequirementsFileGetsAnAddItMessageAndNoInstall() {
        recovery().recover(error(), project(null), "Run tests")
        runQueued()
        assertEquals(0, installs)
        assertEquals(listOf("Can't import sympy. Add it to requirements.txt, then tap Run tests again."), messages)
    }

    @Test
    fun anInstalledModuleThatIsGoneIsInstalledAgain() {
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        probeResult = false // the environment was reset
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(2, installs)
    }

    @Test
    fun anInstalledModuleThatIsStillThereGetsTheFailingMessage() {
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        runQueued()
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("sympy is installed, but importing it still fails. Check the error above.", messages.last())
    }

    @Test
    fun editingRequirementsInstallsAgain() {
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        runQueued()
        File(root, "requirements.txt").writeText("sympy\nnumpy\n")
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(2, installs)
    }

    @Test
    fun aDottedImportWithAnInstalledTopLevelIsNotClaimedInstalledOut() {
        val r = recovery()
        r.recover(error("sympy.core"), project(), "Run tests")
        runQueued()
        assertEquals("Tap Run tests again.", messages.last())
        assertFalse("$messages", messages.any { it.startsWith("Dependencies installed") })
    }
}
