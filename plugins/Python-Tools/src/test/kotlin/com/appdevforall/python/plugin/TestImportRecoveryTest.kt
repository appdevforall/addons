package com.appdevforall.python.plugin

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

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

    private fun error(module: String = "sympy") = CollectionImportError(module)

    @Test
    fun finishRunsOnceOnSuccess() {
        val r = recovery()
        val finished = mutableListOf<TestRecovery.Outcome?>()
        r.installRequirements(project(), "Run tests", error()) { finished += it }
        runQueued()
        assertEquals(listOf(TestRecovery.Outcome.INSTALLED), finished)
        assertTrue("$messages", messages.contains("Dependencies installed. Tap Run tests again."))
    }

    @Test
    fun finishRunsOnceOnFailure() {
        installOutcome = InstallOutcome.Failure(1, null, "ERROR: Could not open requirements file", "")
        val finished = mutableListOf<TestRecovery.Outcome?>()
        recovery().installRequirements(project(), "Run tests", error()) { finished += it }
        runQueued()
        assertEquals(listOf<TestRecovery.Outcome?>(null), finished)
        assertEquals("Install failed: Could not open requirements file", messages.last())
    }

    @Test
    fun aFailedInstallsStdoutReachesTheMessage() {
        // pip names the packages in a version conflict only on stdout.
        installOutcome = InstallOutcome.Failure(
            1,
            null,
            "ERROR: Cannot install -r requirements.txt (line 2) and werkzeug==2.0.0 because these package versions have conflicting dependencies.",
            "The conflict is caused by:\n    The user requested werkzeug==2.0.0\n    flask 3.1.0 depends on Werkzeug>=3.1\n",
        )
        recovery().installRequirements(project(), "Run tests", error()) { }
        runQueued()
        assertEquals("Install failed: flask 3.1.0 depends on Werkzeug>=3.1", messages.last())
    }

    @Test
    fun aFailedInstallsBundledWheelsReachTheMessage() {
        installOutcome = InstallOutcome.Failure(
            1,
            null,
            "WARNING: Retrying (Retry(total=0, connect=None, read=None, redirect=None, status=None)) after connection " +
                "broken by 'NewConnectionError('Failed to establish a new connection')': /simple/flask/\n" +
                "ERROR: Could not find a version that satisfies the requirement flask==3.0.0 (from versions: 3.1.3)\n" +
                "ERROR: No matching distribution found for flask==3.0.0\n",
            "",
            listOf("flask-3.1.3-py3-none-any.whl"),
        )
        recovery().installRequirements(project(), "Run tests", error()) { }
        runQueued()
        assertEquals("No internet. Connect, then tap Run tests again.", messages.last())
    }

    @Test
    fun finishRunsOnceAndIsKeptAsTriedWhenTheProbeIsUnsettled() {
        probeResult = null
        val finished = mutableListOf<TestRecovery.Outcome?>()
        recovery().installRequirements(project(), "Run tests", error()) { finished += it }
        runQueued()
        assertEquals(listOf(TestRecovery.Outcome.TRIED), finished)
        assertTrue("$messages", messages.contains("Tap Run tests again."))
        assertFalse("$messages", messages.any { it.startsWith("Dependencies installed") })
    }

    @Test
    fun finishRunsOnceWhenCancelledDuringTheInstall() {
        val finished = mutableListOf<TestRecovery.Outcome?>()
        val scope = CoroutineScope(Job())
        lateinit var job: Job
        val installing = CompletableDeferred<Unit>()
        val r = recovery(
            install = { installing.complete(Unit); awaitCancellation() },
            launch = { block -> job = scope.launch(start = CoroutineStart.ATOMIC) { block() } },
        )
        val root = project()
        r.installRequirements(root, "Run tests", error()) { finished += it }
        assertTrue(r.isInstallingIn(root))
        // Cancelled inside the install, not before it starts (the next test covers that).
        runBlocking { withTimeout(10_000) { installing.await() } }
        job.cancel()
        runBlocking { job.join() }
        assertEquals(listOf<TestRecovery.Outcome?>(null), finished)
        assertFalse("$messages", messages.any { it.startsWith("Dependencies installed") })
        assertFalse(r.isInstallingIn(root))
    }

    @Test
    fun finishRunsOnceWhenTheScopeIsCancelledBeforeTheBodyStarts() {
        val finished = mutableListOf<TestRecovery.Outcome?>()
        val scope = CoroutineScope(Job().apply { cancel() })
        lateinit var job: Job
        val r = recovery(
            install = { awaitCancellation() },
            launch = { block -> job = scope.launch(start = CoroutineStart.ATOMIC) { block() } },
        )
        val root = project()
        r.installRequirements(root, "Run tests", error()) { finished += it }
        runBlocking { job.join() }
        assertEquals(listOf<TestRecovery.Outcome?>(null), finished)
        assertFalse(r.isInstallingIn(root))
    }

    @Test
    fun aSecondTapDuringTheInstallIsToldToWait() {
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        r.recover(error(), root, "Run tests")
        assertEquals("Still installing. Tap Run tests again when done.", messages.last())
        runQueued()
        assertEquals(1, installs)
    }

    @Test
    fun anotherModuleDuringAnInstallIsToldToWaitThenInstallsLater() {
        val r = recovery()
        val root = project("sympy\nnumpy\n")
        r.recover(error("sympy"), root, "Run tests")
        r.recover(error("numpy"), root, "Run tests")
        assertEquals(TestImportRecovery.stillInstallingMessage("Run tests"), messages.last())
        runQueued()
        assertEquals(1, installs)
        // The refused module's claim was given back, so the next tap installs it.
        r.recover(error("numpy"), root, "Run tests")
        runQueued()
        assertEquals(2, installs)
    }

    @Test
    fun aRunWithNoRequirementsFileSaysSoInAToast() {
        val finished = mutableListOf<TestRecovery.Outcome?>()
        // False: nothing was installed, so a Run tap that stopped the failed run still starts its own.
        assertFalse(recovery().installRequirements(project(requirements = null), "Run current file") { finished += it })
        assertEquals(listOf<TestRecovery.Outcome?>(null), finished)
        assertEquals("A package is missing, and there is no requirements.txt.", messages.last())
        assertTrue((InstallDiagnostics.TOAST_PREFIX + messages.last()).length <= InstallDiagnostics.MAX_TOAST_LENGTH)
        assertEquals(0, installs)
    }

    @Test
    fun aRunInstallDuringAnotherIsToldToWait() {
        val r = recovery()
        val root = project()
        val finished = mutableListOf<TestRecovery.Outcome?>()
        assertTrue(r.installRequirements(root, "Run"))
        // True: the student was told to tap again when it is done, so the tap starts nothing now.
        assertTrue(r.installRequirements(root, "Run") { finished += it })
        assertEquals(listOf<TestRecovery.Outcome?>(null), finished)
        assertEquals(TestImportRecovery.stillInstallingMessage("Run"), messages.last())
        assertEquals(1, messages.count { it == TestImportRecovery.stillInstallingMessage("Run") })
        runQueued()
        assertEquals(1, installs)
    }

    @Test
    fun anInstallInAnotherProjectDoesNotReplaceTheRunningOne() {
        val r = recovery()
        val a = project()
        val b = project()
        r.installRequirements(a, "Run")
        assertTrue(r.installRequirements(b, "Run"))
        assertTrue(r.isInstallingIn(a))
        assertFalse(r.isInstallingIn(b))
        runQueued()
        assertFalse(r.isInstallingIn(a))
        r.installRequirements(b, "Run")
        assertTrue(r.isInstallingIn(b))
        runQueued()
        assertEquals(2, installs)
    }

    @Test
    fun failuresAtTheSameMomentStartOneInstall() {
        val launched = AtomicInteger()
        // The body never runs, so the first install keeps its place for the whole test.
        val r = TestImportRecovery(tracker, { _, _ -> true }, { InstallOutcome.Success }, {}, { launched.incrementAndGet() }, { 0L })
        val root = project()
        val go = CountDownLatch(1)
        val threads = List(8) { thread { go.await(); r.installRequirements(root, "Run") } }
        go.countDown()
        threads.forEach { it.join() }
        assertEquals(1, launched.get())
    }

    @Test
    fun aFailingNoticeGivesThePlaceBack() {
        val finished = mutableListOf<TestRecovery.Outcome?>()
        val r = TestImportRecovery(tracker, { _, _ -> true }, { installs++; InstallOutcome.Success }, {
            if (it.startsWith("Missing dependencies")) throw IllegalStateException("no screen") else messages += it
        }, { queued += it }, { ++clock })
        val root = project()
        assertThrows(IllegalStateException::class.java) { r.installRequirements(root, "Run") { finished += it } }
        assertEquals(listOf<TestRecovery.Outcome?>(null), finished)
        assertFalse(r.isInstallingIn(root))
        assertEquals(0, installs)
    }

    @Test
    fun aModulePipDidNotProvideIsNotInstalledAgainUntilRequirementsChange() {
        probeResult = false
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals("Missing sympy. Check its name or requirements.txt.", messages.last())
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Missing sympy. Check its name or requirements.txt.", messages.last())
        File(root, "requirements.txt").writeText("sympy\nnumpy\n")
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(2, installs)
    }

    @Test
    fun anEditDuringTheInstallIsNotKeptForTheOldRequirements() {
        // pip may have read the edited file, so changing it back runs pip again rather than say it already tried.
        probeResult = false
        val root = project()
        val r = recovery(install = {
            if (++installs == 1) File(root, "requirements.txt").writeText("numpy\n")
            installOutcome
        })
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals("Missing sympy. Check its name or requirements.txt.", messages.last())
        File(root, "requirements.txt").writeText("sympy\n")
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(2, installs)
        // Unchanged during the second install, so its outcome is kept: a third tap doesn't run pip.
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(2, installs)
    }

    @Test
    fun anUnsettledCheckDoesNotRunPipOnEveryTap() {
        // A slow phone: find_spec times out after each install. The next run is the check.
        probeResult = null
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals("Tap Run tests again.", messages.last())
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Missing sympy. Check its name or requirements.txt.", messages.last())
    }

    @Test
    fun aFailedInstallIsTriedAgain() {
        installOutcome = InstallOutcome.Failure(1, null, "ERROR: No matching distribution found for sympy", "")
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        runQueued()
        installOutcome = InstallOutcome.Success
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

    private fun write(root: File, vararg paths: String) = paths.forEach { path ->
        File(root, path).also { it.parentFile?.mkdirs() }.writeText("")
    }

    private fun recoverWithoutInstall(root: File, module: String): List<String> {
        recovery().recover(error(module), root, "Run tests")
        runQueued()
        assertEquals(0, installs)
        return messages
    }

    @Test
    fun aMissingSubmoduleOfAPackageInTheProjectIsNamedWithoutInstalling() {
        val root = project()
        write(root, "app/__init__.py")
        assertEquals(listOf("Can't import app.models: app/models.py is missing."), recoverWithoutInstall(root, "app.models"))
    }


    @Test
    fun aModuleWhoseFileExistsSaysSoWithoutInstalling() {
        val root = project()
        write(root, "helpers.py")
        assertEquals(listOf("Can't import helpers, though helpers.py exists."), recoverWithoutInstall(root, "helpers"))
    }

    @Test
    fun aMisspelledSubmoduleInASrcLayoutSaysToCheckTheNameWithoutInstalling() {
        val root = project()
        write(root, "src/shop/__init__.py", "src/shop/cart.py")
        assertEquals(listOf("Can't import shop.crat. Check its name and folder."), recoverWithoutInstall(root, "shop.crat"))
    }

    @Test
    fun aHelperInAnotherTestFolderSaysToCheckTheNameWithoutInstalling() {
        val root = project()
        write(root, "tests/helpers.py", "tests/unit/test_cart.py")
        assertEquals(listOf("Can't import helpers. Check its name and folder."), recoverWithoutInstall(root, "helpers"))
    }

    @Test
    fun aDataFolderWithAPackagesNameDoesNotStopTheInstall() {
        val root = project("pandas\n")
        write(root, "data/pandas/sales.csv")
        recovery().recover(error("pandas"), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Dependencies installed. Tap Run tests again.", messages.last())
    }

    @Test
    fun aNamespaceFolderHoldingPythonStopsTheInstall() {
        for (path in listOf("lib/shop/cart.py", "lib/shop/cart/__init__.py", "shop/cart/views/home.py")) {
            messages.clear()
            val root = project()
            write(root, path)
            assertEquals(listOf("Can't import shop. Check its name and folder."), recoverWithoutInstall(root, "shop"))
        }
    }

    @Test
    fun aWrongCaseImportWithNoRequirementsFileSaysToMatchTheCase() {
        // `from Utils import f` with only utils.py: Python matches names exactly.
        val root = project(null)
        write(root, "utils.py", "test_utils.py")
        assertEquals(listOf("Can't import Utils. Match the case of utils.py."), recoverWithoutInstall(root, "Utils"))
    }

    @Test
    fun aLowercaseImportNextToAFileInAnotherCaseKeepsTheUsualMessage() {
        // `import pandas` next to the student's Pandas.py: the package, missing from requirements.txt, is as likely.
        probeResult = false
        val r = recovery()
        val root = project("flask\n")
        write(root, "Pandas.py", "test_data.py")
        r.recover(error("pandas"), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Missing pandas. Check its name or requirements.txt.", messages.last())
    }

    @Test
    fun aLowercaseImportNextToAFileInAnotherCaseWithNoRequirementsFileKeepsTheUsualMessage() {
        val root = project(null)
        write(root, "Pandas.py")
        assertEquals(listOf("Missing pandas. Check its name or requirements.txt."), recoverWithoutInstall(root, "pandas"))
    }

    @Test
    fun aCaseMatchBelowTheProjectFolderIsNotNamed() {
        // tests/utils.py may not be importable from the test that does `import Utils`, so it isn't named.
        probeResult = false
        val r = recovery()
        val root = project("requests\n")
        write(root, "tests/utils.py", "test_utils.py")
        r.recover(error("Utils"), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Missing Utils. Check its name or requirements.txt.", messages.last())
    }

    @Test
    fun aFailedInstallIsFollowedByTheCaseMessage() {
        // Offline, pip fails every time; renaming the file needs no network, so the case is still named.
        installOutcome = InstallOutcome.Failure(1, null, "ERROR: Could not find a version that satisfies the requirement requests", "")
        val r = recovery()
        val root = project("requests\n")
        write(root, "utils.py", "test_utils.py")
        r.recover(error("Utils"), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Can't import Utils. Match the case of utils.py.", messages.last())
        val stderr = "ERROR: Could not find a version that satisfies the requirement requests"
        assertEquals(TestRecovery.installFailureMessage(1, null, stderr, "Run tests"), messages[messages.size - 2])
    }

    @Test
    fun aFailedInstallForALowercaseNameNextToAFileInAnotherCaseShowsOnlyTheFailure() {
        installOutcome = InstallOutcome.Failure(1, null, "ERROR: Could not find a version that satisfies the requirement flask", "")
        val r = recovery()
        val root = project("flask\n")
        write(root, "Pandas.py")
        r.recover(error("pandas"), root, "Run tests")
        runQueued()
        assertEquals(2, messages.size)
        assertFalse("$messages", messages.any { "Match the case" in it })
    }

    @Test
    fun aFailedInstallWithNoCaseMatchShowsOnlyTheFailure() {
        installOutcome = InstallOutcome.Failure(1, null, "ERROR: Could not find a version that satisfies the requirement requests", "")
        val r = recovery()
        val root = project("requests\n")
        r.recover(error("requests"), root, "Run tests")
        runQueued()
        assertEquals(2, messages.size)
        assertFalse("$messages", messages.any { "Match the case" in it })
    }

    @Test
    fun aWrongCaseImportInstallsFirstThenSaysToMatchTheCase() {
        probeResult = false
        val r = recovery()
        val root = project("requests\n")
        write(root, "utils.py", "test_utils.py")
        r.recover(error("Utils"), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Can't import Utils. Match the case of utils.py.", messages.last())
        // pip didn't provide it, so the next tap names the case again without running pip.
        r.recover(error("Utils"), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Can't import Utils. Match the case of utils.py.", messages.last())
    }

    @Test
    fun aWrongCasePackageInADottedImportInstallsFirstThenNamesTheFolder() {
        probeResult = false
        val r = recovery()
        val root = project()
        // `import Shop.cart` with the student's shop package: pytest reports the first part, Shop.
        write(root, "shop/__init__.py", "shop/cart.py")
        r.recover(error("Shop"), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Can't import Shop. Match the case of shop/.", messages.last())
        r.recover(error("Shop"), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Can't import Shop. Match the case of shop/.", messages.last())
    }

    @Test
    fun aReinstallAfterTheModuleIsGoneAlsoNamesTheCase() {
        val r = recovery()
        val root = project()
        write(root, "utils.py")
        r.recover(error("Utils"), root, "Run tests")
        runQueued()
        assertEquals("Dependencies installed. Tap Run tests again.", messages.last())
        // The environment lost it: the recheck installs again, and pip doesn't provide it this time.
        probeResult = false
        r.recover(error("Utils"), root, "Run tests")
        runQueued()
        assertEquals(2, installs)
        assertEquals("Can't import Utils. Match the case of utils.py.", messages.last())
    }

    @Test
    fun aPackageWhoseNameDiffersInCaseFromAStudentFileIsStillInstalled() {
        // pycryptodome's Crypto, with the student's own crypto.py.
        val root = project("pycryptodome\n")
        write(root, "crypto.py", "test_cipher.py")
        recovery().recover(error("Crypto"), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Dependencies installed. Tap Run tests again.", messages.last())
    }

    @Test
    fun aWrongCasePackageIsNamedAsAFolder() {
        val root = project(null)
        write(root, "shop/__init__.py", "shop/cart.py")
        assertEquals(listOf("Can't import Shop. Match the case of shop/."), recoverWithoutInstall(root, "Shop"))
    }

    @Test
    fun aLowercaseNameNextToAPackageInAnotherCaseKeepsTheUsualMessage() {
        // `import shop.cart` with the student's Shop package: pytest reports shop, which a package on PyPI could be.
        val root = project(null)
        write(root, "Shop/__init__.py", "Shop/cart.py")
        assertEquals(listOf("Missing shop. Check its name or requirements.txt."), recoverWithoutInstall(root, "shop"))
    }

    @Test
    fun aTemplateNameInAnotherCaseBelowTheProjectFolderSaysToCheckTheFileName() {
        val root = project(null)
        write(root, "tests/Main.py")
        assertEquals(listOf("Can't find main.py. Check the file name."), recoverWithoutInstall(root, "main"))
    }

    @Test
    fun aSubmoduleInAnotherCaseIsNamedWithoutInstalling() {
        val root = project()
        write(root, "shop/__init__.py", "shop/cart.py")
        assertEquals(listOf("Can't import shop.Cart. Match the case of cart.py."), recoverWithoutInstall(root, "shop.Cart"))
    }

    @Test
    fun anExactMatchElsewhereWinsOverACaseMatch() {
        val root = project()
        write(root, "src/utils.py", "Utils.py")
        assertEquals(listOf("Can't import utils. Check its name and folder."), recoverWithoutInstall(root, "utils"))
    }

    @Test
    fun aDottedNameIsNotPointedAtAModuleFile() {
        // utils.py can't hold utils.helpers, so matching its case wouldn't help.
        val root = project(null)
        write(root, "utils.py")
        assertEquals(listOf("Missing Utils.helpers. Check its name or requirements.txt."), recoverWithoutInstall(root, "Utils.helpers"))
    }

    @Test
    fun aTemplateNameInAnotherCaseGetsTheCaseMessage() {
        // The Starter test does `from main import greet`; Main.py is the same file with the wrong case.
        val root = project()
        write(root, "Main.py", "test_main.py")
        assertEquals(listOf("Can't import main. Match the case of Main.py."), recoverWithoutInstall(root, "main"))
    }

    @Test
    fun aFolderInAnotherCaseWithNoPythonFilesStillInstalls() {
        val root = project("requests\n")
        write(root, "Requests/notes.txt")
        recovery().recover(error("requests"), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
    }

    @Test
    fun aMissingConftestImportInstallsWhenNothingInTheProjectHasTheName() {
        // The conftest exit-4 case reaches recover() like any other collection error.
        val root = project("factory-boy\n")
        write(root, "tests/conftest.py")
        recovery().recover(TestRecovery.collectionImportError(4, "ImportError while loading conftest '/p/tests/conftest.py'.\nE   ModuleNotFoundError: No module named 'factory'")!!, root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Dependencies installed. Tap Run tests again.", messages.last())
    }

    @Test
    fun aRenamedMainSaysToCheckTheFileNameWithoutInstalling() {
        // The Starter template's test_main.py does `from main import greet`.
        val root = project("# no packages yet\n")
        write(root, "greet.py", "test_main.py")
        assertEquals(listOf("Can't find main.py. Check the file name."), recoverWithoutInstall(root, "main"))
    }

    @Test
    fun aMissingAppWithNoRequirementsFileSaysToCheckTheFileName() {
        assertEquals(listOf("Can't find app.py. Check the file name."), recoverWithoutInstall(project(null), "app"))
    }

    @Test
    fun aMainUnderSrcGetsTheElsewhereMessage() {
        val root = project()
        write(root, "src/main.py")
        assertEquals(listOf("Can't import main. Check its name and folder."), recoverWithoutInstall(root, "main"))
    }

    @Test
    fun aRenamedConfigSaysToCheckTheFileNameWithoutInstalling() {
        // The Flask template's app.py does `app.config.from_object("config")`, so a renamed config.py fails collection.
        val root = project("flask\n")
        write(root, "app.py", "settings.py", "test_app.py")
        assertEquals(listOf("Can't find config.py. Check the file name."), recoverWithoutInstall(root, "config"))
    }

    @Test
    fun noRequirementsFileNamesBothCausesAndDoesNotInstall() {
        // The module may be the student's own, renamed: saying to add it to requirements.txt would fetch an unrelated
        // package of that name.
        assertEquals(listOf("Missing sympy. Check its name or requirements.txt."), recoverWithoutInstall(project(null), "sympy"))
    }

    private fun bigProject(requirements: String?): File {
        val root = project(requirements)
        val data = File(root, "data").apply { mkdirs() }
        repeat(TestRecovery.MAX_ENTRIES) { File(data, "f$it.csv").createNewFile() }
        return root
    }

    @Test
    fun aProjectTooBigToSearchStillInstalls() {
        val root = bigProject("sympy\n")
        recovery().recover(error(), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Dependencies installed. Tap Run tests again.", messages.last())
    }

    @Test
    fun aProjectTooBigToSearchWithNoRequirementsFileDoesNotInstall() {
        assertEquals(listOf("Missing sympy. Check its name or requirements.txt."), recoverWithoutInstall(bigProject(null), "sympy"))
    }

    @Test
    fun aFolderThatCantBeListedStillInstalls() {
        val root = project()
        write(root, "locked/notes.txt")
        val locked = File(root, "locked")
        locked.setReadable(false)
        if (locked.listFiles() != null) {
            // Root can list any folder; then there is nothing to test.
            locked.setReadable(true)
            org.junit.Assume.assumeTrue("can't make a folder unreadable here (running as root?)", false)
        }
        try {
            recovery().recover(error(), root, "Run tests")
            runQueued()
        } finally {
            locked.setReadable(true)
        }
        assertEquals(1, installs)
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
        assertEquals("sympy is installed but fails to import. See above.", messages.last())
    }

    @Test
    fun aRecheckThatCantTellDoesNotSayInstalledAndTheNextTapInstalls() {
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        runQueued()
        probeResult = null
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals("Tap Run tests again.", messages.last())
        assertFalse("$messages", messages.any { it.contains("is installed but") })
        assertEquals(1, installs)
        probeResult = true
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(2, installs)
    }

    @Test
    fun aStaleRecheckLeavesANewerInstallsClaim() {
        val r = recovery()
        val root = project()
        r.recover(error(), root, "Run tests")
        runQueued()
        // A tap's recheck is queued; requirements.txt changes and another tap starts an install before it runs.
        r.recover(error(), root, "Run tests")
        File(root, "requirements.txt").writeText("sympy\nnumpy\n")
        r.recover(error(), root, "Run tests")
        probeResult = false
        val recheck = queued.removeAt(0)
        runBlocking { recheck() }
        // The recheck found the newer claim, so it waits rather than starting a second install, and the claim stays.
        assertEquals(TestImportRecovery.stillInstallingMessage("Run tests"), messages.last())
        val stamp = TestRecovery.requirementsStamp(File(root, "requirements.txt"))
        assertSame(TestRecovery.Claim.Installing, tracker.claim("${root.path}:sympy", stamp))
        probeResult = true
        runQueued()
        assertEquals(2, installs)
        r.recover(error(), root, "Run tests")
        runQueued()
        assertEquals(2, installs)
        assertEquals("sympy is installed but fails to import. See above.", messages.last())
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

    @Test
    fun aDottedImportThatStillFailsNamesTheWholeModuleWithoutInstallingAgain() {
        // flask.ext is gone from Flask, but find_spec("flask") is True.
        val r = recovery()
        val root = project("flask\n")
        r.recover(error("flask.ext"), root, "Run tests")
        runQueued()
        r.recover(error("flask.ext"), root, "Run tests")
        runQueued()
        assertEquals(1, installs)
        assertEquals("Missing flask.ext. Check its name or requirements.txt.", messages.last())
        assertFalse("$messages", messages.any { it.contains("is installed but") })
    }

    @Test
    fun everyWaitMessageFitsAToast() {
        // Run's own check passes "Run"; Run app, Run current file and Run tests pass their names. Install requirements
        // runs its own install and is never told to wait here.
        for (label in listOf("Run", "Run app", "Run current file", "Run tests")) {
            val toast = InstallDiagnostics.TOAST_PREFIX + TestImportRecovery.stillInstallingMessage(label)
            assertTrue("${toast.length}: $toast", toast.length <= InstallDiagnostics.MAX_TOAST_LENGTH)
        }
    }
}
