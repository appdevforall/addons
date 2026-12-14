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

    @Test
    fun existingFileOrFolderIsOwn() {
        val root = tmp.newFolder()
        File(root, "helpers.py").writeText("")
        File(root, "pkg").mkdir()
        File(root, "src").mkdir()
        File(root, "src/lib.py").writeText("")
        assertTrue(TestRecovery.isOwnModule(root, "helpers", "test_x.py", null))
        assertTrue(TestRecovery.isOwnModule(root, "pkg.sub", "test_x.py", null))
        assertTrue(TestRecovery.isOwnModule(root, "lib", "test_x.py", null))
        assertFalse(TestRecovery.isOwnModule(root, "sympy", "test_x.py", null))
    }

    @Test
    fun renamedMainIsOwnWhenTestIsNamedForIt() {
        val root = tmp.newFolder()
        assertTrue(TestRecovery.isOwnModule(root, "main", "test_main.py", "flask\n"))
        assertTrue(TestRecovery.isOwnModule(root, "main", "tests/main_test.py", null))
    }

    @Test
    fun listedPackageIsNotOwnEvenWhenTestIsNamedForIt() {
        val root = tmp.newFolder()
        assertFalse(TestRecovery.isOwnModule(root, "sympy", "test_sympy.py", "# math\nSymPy==1.12\n"))
        assertFalse(TestRecovery.isOwnModule(root, "my_pkg", "test_my_pkg.py", "my-pkg>=1\n"))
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
