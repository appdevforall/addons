package com.appdevforall.python.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TestRecoveryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun collectionOutput(path: String, module: String) = """
        ==================================== ERRORS ====================================
        ______________________ ERROR collecting $path ______________________
        ImportError while importing test module '/p/$path'.
        E   ModuleNotFoundError: No module named '$module'
        =========================== short test summary info ============================
    """.trimIndent()

    @Test
    fun parsesModuleAndTestFile() {
        val error = TestRecovery.collectionImportError(collectionOutput("tests/test_main.py", "main"))
        assertNotNull(error)
        assertEquals("main", error!!.module)
        assertEquals("tests/test_main.py", error.testPath)
    }

    @Test
    fun noCollectionErrorIsNull() {
        assertNull(TestRecovery.collectionImportError("E   ModuleNotFoundError: No module named 'x'"))
    }

    private fun own(r: TestRecovery.Resolution) = (r as? TestRecovery.Resolution.Own)?.path

    @Test
    fun fileOrPackageInTheProjectIsOwn() {
        val root = tmp.newFolder()
        File(root, "helpers.py").writeText("")
        File(root, "pkg").mkdir()
        File(root, "pkg/__init__.py").writeText("")
        File(root, "pkg/sub.py").writeText("")
        assertEquals("helpers.py", own(TestRecovery.resolve(root, "helpers")))
        assertEquals("pkg/", own(TestRecovery.resolve(root, "pkg")))
        assertEquals("pkg/sub.py", own(TestRecovery.resolve(root, "pkg.sub")))
    }

    @Test
    fun aFolderWithoutInitIsANamespacePackageSoItIsOwn() {
        val root = tmp.newFolder()
        File(root, "pkg").mkdir()
        assertEquals("pkg/", own(TestRecovery.resolve(root, "pkg")))
    }

    @Test
    fun aMissingSubmoduleUnderAnExistingPackageIsNamed() {
        val root = tmp.newFolder()
        File(root, "app").mkdir()
        File(root, "app/__init__.py").writeText("")
        val r = TestRecovery.resolve(root, "app.models")
        assertEquals("app/models.py", (r as TestRecovery.Resolution.MissingPart).path)
        assertEquals("Can't import app.models: app/models.py is missing.", TestRecovery.missingPartMessage("app.models", r.path))
    }

    @Test
    fun aNamespaceFolderMissingItsFileIsNamed() {
        val root = tmp.newFolder()
        File(root, "app").mkdir()
        val r = TestRecovery.resolve(root, "app.models.user")
        assertEquals("app/models.py", (r as TestRecovery.Resolution.MissingPart).path)
    }

    @Test
    fun aSrcLayoutModuleIsReportedAsHiddenFromTests() {
        val root = tmp.newFolder()
        File(root, "src/app").mkdirs()
        File(root, "src/app/__init__.py").writeText("")
        val r = TestRecovery.resolve(root, "app")
        assertEquals("app", (r as TestRecovery.Resolution.InSrc).top)
        assertEquals("Can't import app: it is in src/, where tests can't see it. Move it into the project folder.", TestRecovery.inSrcMessage("app"))
    }

    @Test
    fun aRootModuleWinsOverSrc() {
        val root = tmp.newFolder()
        File(root, "src").mkdir()
        File(root, "src/main.py").writeText("")
        File(root, "main.py").writeText("")
        assertEquals("main.py", own(TestRecovery.resolve(root, "main")))
    }

    @Test
    fun aMissingFileIsNotInTheProjectSoTheInstallStillRuns() {
        val root = tmp.newFolder()
        // A renamed main.py, and pip packages whose import name differs from their pip name: none is decided by name.
        for (module in listOf("main", "yaml", "sklearn", "PIL", "cv2", "bs4", "dotenv", "dateutil", "yaml.constructor")) {
            assertTrue(module, TestRecovery.resolve(root, module) === TestRecovery.Resolution.NotInProject)
        }
    }

    @Test
    fun ownFileMessageNamesThePathThatExists() {
        val msg = TestRecovery.ownFileMessage("main", "src/main.py")
        assertTrue(msg, msg.contains("src/main.py exists, but the error is inside it"))
    }

    @Test
    fun noRequirementsFileGetsAnAddItMessage() {
        assertEquals(
            "Can't import sympy. Add it to requirements.txt, then tap Run tests again.",
            TestRecovery.noRequirementsMessage("sympy.core"),
        )
    }

    @Test
    fun renamedMainGetsBothCausesAfterTheInstall() {
        val msg = TestRecovery.stillMissingMessage("main", "test_main.py", "Run tests")
        assertEquals("Can't import main. If main is your own file, check its name; if it's a package, add it to requirements.txt.", msg)
    }

    @Test
    fun testRequestsWithoutTheRequirementIsNotOnlyYourOwnFile() {
        val msg = TestRecovery.stillMissingMessage("requests", "tests/test_requests.py", "Run tests")
        assertTrue(msg, msg.contains("if it's a package, add it to requirements.txt"))
    }

    @Test
    fun otherTestNamesKeepTheNotListedMessage() {
        assertEquals(
            "requirements.txt doesn't install sympy. Add the package that provides it, then tap Run tests again.",
            TestRecovery.stillMissingMessage("sympy", "test_x.py", "Run tests"),
        )
    }

    @Test
    fun installTrackerRunsOneInstallPerKey() {
        val t = TestRecovery.InstallTracker()
        assertEquals(TestRecovery.Claim.CLAIMED, t.claim("k", "1"))
        assertEquals(TestRecovery.Claim.INSTALLING, t.claim("k", "1"))
        t.finish("k", "1", installed = true)
        assertEquals(TestRecovery.Claim.INSTALLED, t.claim("k", "1"))
    }

    @Test
    fun installedKeyRetriesWhenRequirementsChange() {
        val t = TestRecovery.InstallTracker()
        t.claim("k", "1")
        t.finish("k", "1", installed = true)
        assertEquals(TestRecovery.Claim.CLAIMED, t.claim("k", "2"))
        assertEquals(TestRecovery.Claim.INSTALLING, t.claim("k", "2"))
    }

    @Test
    fun notInstalledReleasesTheKey() {
        val t = TestRecovery.InstallTracker()
        t.claim("k", "1")
        t.finish("k", "1", installed = false)
        assertEquals(TestRecovery.Claim.CLAIMED, t.claim("k", "1"))
    }

    @Test
    fun requirementsStampIsAContentHash() {
        val f = tmp.newFile("requirements.txt")
        f.writeText("aaa\n")
        val before = TestRecovery.requirementsStamp(f)
        f.writeText("bbb\n")
        assertFalse("same size, different text", before == TestRecovery.requirementsStamp(f))
        f.writeText("aaa\n")
        assertEquals(before, TestRecovery.requirementsStamp(f))
        assertEquals("", TestRecovery.requirementsStamp(File(tmp.root, "none.txt")))
    }

    private fun noTestsOutput(root: File): String {
        val p = ProcessBuilder("sh", "-c", TestRecovery.noTestsShell()).directory(root).redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().readText().also { p.waitFor() }
    }

    @Test
    fun noTestsMessageIgnoresTestFilesInFoldersPytestSkips() {
        val root = tmp.newFolder()
        for (dir in listOf("venv", ".venv", "build", "dist", "node_modules", ".git/x", "lib.egg", "CVS", "myenv")) {
            File(root, dir).mkdirs()
            File(root, "$dir/test_lib.py").writeText("")
        }
        File(root, "myenv/pyvenv.cfg").writeText("")
        assertTrue(noTestsOutput(root).startsWith("No tests yet."))
        File(root, "tests").mkdir()
        File(root, "tests/test_app.py").writeText("")
        assertTrue(noTestsOutput(root).startsWith("pytest found no tests to run."))
    }

    @Test
    fun failureShowsLastPipErrorLine() {
        val msg = TestRecovery.installFailureMessage(1, null, "Collecting x\nERROR: Could not open requirements file", "Run tests")
        assertEquals("Dependency install failed: Could not open requirements file", msg)
    }

    @Test
    fun offlineFailureGetsAnOfflineHint() {
        val stderr = "WARNING: Retrying (Retry(total=4)) after connection broken by 'NewConnectionError(Failed to establish a new connection)'\n" +
            "ERROR: No matching distribution found for sympy"
        val msg = TestRecovery.installFailureMessage(1, null, stderr, "Run tests")
        assertTrue(msg, msg.contains("internet connection"))
        assertTrue(msg, msg.contains("tap Run tests again"))
    }

    @Test
    fun unknownPackageSaysToCheckRequirements() {
        val msg = TestRecovery.installFailureMessage(1, null, "ERROR: No matching distribution found for sympyy", "Run tests")
        assertTrue(msg, msg.contains("requirements.txt"))
        assertFalse(msg, msg.contains("internet"))
    }

    @Test
    fun emptyOutputFallsBackToExitCode() {
        assertEquals("Dependency install failed (exit 7).", TestRecovery.installFailureMessage(7, null, "", "Run tests"))
    }

    @Test
    fun moduleCheckLooksUpTheTopLevelPackageWithoutImportingIt() {
        val script = TestRecovery.moduleCheckScript(File("/p"), "sympy.core") { "'$it'" }
        assertTrue(script, script.contains("find_spec(\"sympy\")"))
        assertFalse(script, script.contains("import sympy"))
        assertTrue(script, script.contains("sys.exit(0 if"))
        assertTrue(script, script.contains(TestRecovery.PROBE_NOT_FOUND.toString()))
    }

    @Test
    fun onlyTheNotFoundExitCodeMeansNotInstalled() {
        assertEquals(true, TestRecovery.probeVerdict(true, null))
        assertEquals(false, TestRecovery.probeVerdict(false, TestRecovery.PROBE_NOT_FOUND))
        // A crash (1), a timeout or a failed library load must not be read as "not installed".
        assertNull(TestRecovery.probeVerdict(false, 1))
        assertNull(TestRecovery.probeVerdict(false, null))
    }
}
