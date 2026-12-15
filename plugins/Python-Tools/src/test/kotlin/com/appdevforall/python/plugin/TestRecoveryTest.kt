package com.appdevforall.python.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun parsesTheModuleFromACollectionError() {
        assertEquals("main", TestRecovery.collectionImportError(2, collectionOutput("tests/test_main.py", "main"))?.module)
    }

    @Test
    fun aConftestImportErrorWithExit4IsRecognized() {
        // pytest exits 4 (usage error) when conftest.py can't be imported; there is no "ERROR collecting" header.
        val output = """
            ImportError while loading conftest '/p/tests/conftest.py'.
            tests/conftest.py:1: in <module>
                import factory
            E   ModuleNotFoundError: No module named 'factory'
        """.trimIndent()
        assertEquals("factory", TestRecovery.collectionImportError(4, output)?.module)
        assertEquals("main", TestRecovery.collectionImportError(4, collectionOutput("test_main.py", "main"))?.module)
    }

    @Test
    fun otherExitCodesAreNotCollectionErrors() {
        // Exit 1: tests ran and failed; their output can print text that looks like a collection error.
        assertNull(TestRecovery.collectionImportError(1, collectionOutput("test_main.py", "main")))
        assertNull(TestRecovery.collectionImportError(5, collectionOutput("test_main.py", "main")))
    }

    @Test
    fun noCollectionErrorIsNull() {
        assertNull(TestRecovery.collectionImportError(2, "E   ModuleNotFoundError: No module named 'x'"))
    }

    private fun own(r: TestRecovery.Resolution?) = (r as? TestRecovery.Resolution.Own)?.path

    private fun write(root: File, vararg paths: String) = paths.forEach { path ->
        File(root, path).also { it.parentFile?.mkdirs() }.writeText("")
    }

    @Test
    fun fileOrPackageInTheProjectFolderIsOwn() {
        val root = tmp.newFolder()
        write(root, "helpers.py", "pkg/__init__.py", "pkg/sub.py")
        assertEquals("helpers.py", own(TestRecovery.resolve(root, "helpers")))
        assertEquals("pkg/", own(TestRecovery.resolve(root, "pkg")))
        assertEquals("pkg/sub.py", own(TestRecovery.resolve(root, "pkg.sub")))
        assertEquals(
            "Can't import pkg.sub, though pkg/sub.py exists. See the error above.",
            TestRecovery.ownFileMessage("pkg.sub", "pkg/sub.py"),
        )
    }

    @Test
    fun aMissingSubmoduleUnderAPackageInTheProjectFolderIsNamed() {
        val root = tmp.newFolder()
        write(root, "app/__init__.py", "app/models/__init__.py")
        assertEquals("app/views.py", (TestRecovery.resolve(root, "app.views") as TestRecovery.Resolution.MissingPart).path)
        assertEquals("app/models/user.py", (TestRecovery.resolve(root, "app.models.user") as TestRecovery.Resolution.MissingPart).path)
        assertEquals("Can't import app.views: app/views.py is missing.", TestRecovery.missingPartMessage("app.views", "app/views.py"))
    }

    @Test
    fun unclearCasesResolveToNothing() {
        val root = tmp.newFolder()
        // A namespace folder (no __init__.py), a module used as a package, and a package that also exists under src/.
        write(root, "ns/a.py", "mod.py", "dup/__init__.py", "src/dup/__init__.py", "src/dup/real.py")
        for (module in listOf("ns", "ns.b", "mod.sub", "dup.reel", "missing", "missing.sub")) {
            assertNull(module, TestRecovery.resolve(root, module))
        }
    }

    @Test
    fun aMisspelledSubmoduleInASrcLayoutIsUnclear() {
        // pytest's pythonpath = src can make src/ importable, so neither "move it" nor "it's missing" is safe to say.
        val root = tmp.newFolder()
        write(root, "src/shop/__init__.py", "src/shop/cart.py")
        assertNull(TestRecovery.resolve(root, "shop.crat"))
        assertFalse(TestRecovery.mayBeAPackage(root, "shop.crat"))
    }

    @Test
    fun aHelperInAnotherTestFolderIsNotAPackage() {
        val root = tmp.newFolder()
        write(root, "tests/helpers.py", "tests/unit/test_cart.py")
        assertNull(TestRecovery.resolve(root, "helpers"))
        assertFalse(TestRecovery.mayBeAPackage(root, "helpers"))
    }

    @Test
    fun nothingInTheProjectMayBeAPackage() {
        val root = tmp.newFolder()
        // A venv inside the project holds installed packages, not the student's modules.
        write(root, "main.py", ".venv/lib/python3.12/site-packages/yaml/__init__.py", "venv/lib/sympy.py")
        File(root, "env").mkdir()
        write(root, "env/pyvenv.cfg", "env/lib/requests.py")
        for (module in listOf("yaml", "yaml.constructor", "sympy", "requests", "PIL")) {
            assertTrue(module, TestRecovery.mayBeAPackage(root, module))
        }
        assertFalse(TestRecovery.mayBeAPackage(root, "main"))
    }

    @Test
    fun theGenericMessageFitsAToast() {
        val msg = TestRecovery.genericMessage("helpers")
        assertEquals("Can't import helpers. Check its name or add it to requirements.txt.", msg)
        assertTrue(msg.length <= 72)
    }

    @Test
    fun everyMessageFitsAToastWithALongModuleName() {
        val long = "sqlalchemy.orm.session.scoped_registry.very_long_part"
        val path = "app/models/very/deeply/nested/folder/structure/models.py"
        val messages = mapOf(
            "generic" to TestRecovery.genericMessage(long),
            "genericShort" to TestRecovery.genericMessage("sqlalchemy.orm"),
            "own" to TestRecovery.ownFileMessage(long, path),
            "ownShort" to TestRecovery.ownFileMessage("app.models", "app/models.py"),
            "missingPart" to TestRecovery.missingPartMessage(long, path),
            "installed" to TestRecovery.installedButFailingMessage("a_very_long_top_level_package_name_that_goes_on_and_on_and_on.sub"),
        )
        for ((kind, msg) in messages) {
            assertTrue("$kind (${msg.length}): $msg", msg.length <= TestRecovery.MAX_MESSAGE)
        }
        // The meaning survives: the last part of a long dotted name is kept.
        assertTrue(messages.getValue("generic").contains("registry") || messages.getValue("generic").contains("part"))
        assertEquals("Can't import helpers. Check its name or add it to requirements.txt.", TestRecovery.genericMessage("helpers"))
    }

    @Test
    fun aLinkBackToAnAncestorFolderIsNotFollowed() {
        val root = tmp.newFolder()
        write(root, "app/helpers.py")
        java.nio.file.Files.createSymbolicLink(File(root, "app/loop").toPath(), root.toPath())
        val search = TestRecovery.locations(root, "helpers")
        assertFalse(search.capped)
        assertEquals(listOf(File(root, "app/helpers.py")), search.matches)
        assertFalse(TestRecovery.mayBeAPackage(root, "helpers"))
    }

    @Test
    fun aSearchThatHitsTheCapIsUnsure() {
        val root = tmp.newFolder()
        write(root, "main.py", *(1..20).map { "pkg/f$it.py" }.toTypedArray())
        assertFalse(TestRecovery.locations(root, "yaml", maxEntries = 50).capped)
        assertTrue(TestRecovery.mayBeAPackage(root, "yaml", maxEntries = 50))
        assertTrue(TestRecovery.locations(root, "yaml", maxEntries = 10).capped)
        // Unsure: no install, as if a match might exist.
        assertFalse(TestRecovery.mayBeAPackage(root, "yaml", maxEntries = 10))
    }

    @Test
    fun aMissingPartIsNotReportedWhenTheSearchHitsTheCap() {
        val root = tmp.newFolder()
        write(root, "shop/__init__.py", *(1..20).map { "other/f$it.py" }.toTypedArray())
        assertTrue(TestRecovery.resolve(root, "shop.crat") is TestRecovery.Resolution.MissingPart)
        assertNull(TestRecovery.resolve(root, "shop.crat", maxEntries = 5))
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
