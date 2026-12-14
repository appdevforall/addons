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
}
