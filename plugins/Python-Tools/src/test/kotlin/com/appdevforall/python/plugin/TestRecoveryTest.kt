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
            "Can't import pkg.sub, though pkg/sub.py exists.",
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
        assertFalse(mayBeAPackage(root, "shop.crat"))
    }

    @Test
    fun aHelperInAnotherTestFolderIsNotAPackage() {
        val root = tmp.newFolder()
        write(root, "tests/helpers.py", "tests/unit/test_cart.py")
        assertNull(TestRecovery.resolve(root, "helpers"))
        assertFalse(mayBeAPackage(root, "helpers"))
    }

    @Test
    fun nothingInTheProjectMayBeAPackage() {
        val root = tmp.newFolder()
        // A venv inside the project holds installed packages, not the student's modules.
        write(root, "main.py", ".venv/lib/python3.12/site-packages/yaml/__init__.py", "venv/lib/sympy.py")
        File(root, "env").mkdir()
        write(root, "env/pyvenv.cfg", "env/lib/requests.py")
        for (module in listOf("yaml", "yaml.constructor", "sympy", "requests", "PIL")) {
            assertTrue(module, mayBeAPackage(root, module))
        }
        assertFalse(mayBeAPackage(root, "main"))
    }

    @Test
    fun aBuildFolderIsNotTheStudentsPackageCalledBuild() {
        // pypa's build package, imported by a project whose build/ and dist/ folders hold its own output.
        val root = tmp.newFolder()
        write(root, "main.py", "build/lib/main.py", "dist/app-1.0.tar.gz")
        assertTrue(mayBeAPackage(root, "build"))
        assertTrue(mayBeAPackage(root, "dist"))
        // A build.py the student wrote is still theirs.
        val own = tmp.newFolder()
        write(own, "build.py", "build/lib/main.py")
        assertFalse(mayBeAPackage(own, "build"))
    }

    @Test
    fun aPackageTheStudentNamedBuildIsStillTheirs() {
        val root = tmp.newFolder()
        write(root, "build/__init__.py", "build/steps.py", "tests/test_steps.py")
        assertFalse(mayBeAPackage(root, "build"))
        val missing = TestRecovery.resolve(root, "build.stepz")
        assertTrue(missing is TestRecovery.Resolution.MissingPart)
        assertEquals("build/stepz.py", (missing as TestRecovery.Resolution.MissingPart).path)
    }

    /** What recover() checks before installing: nothing in the project has the top name, and the search could tell. */
    private fun mayBeAPackage(root: File, module: String, maxEntries: Int = TestRecovery.MAX_ENTRIES): Boolean =
        TestRecovery.locations(root, module.substringBefore('.'), maxEntries).let { !it.capped && it.matches.isEmpty() }

    @Test
    fun theGenericMessageFitsAToast() {
        val msg = TestRecovery.genericMessage("helpers")
        assertEquals("Can't import helpers. Is it in requirements.txt?", msg)
        assertFitsAToast("generic", msg)
    }

    /** The whole toast, with the prefix `notify` adds, as InstallDiagnosticsTest checks its own messages. */
    private fun assertFitsAToast(kind: String, msg: String) {
        val toast = InstallDiagnostics.TOAST_PREFIX + msg
        assertTrue("$kind (${toast.length}): $toast", toast.length <= InstallDiagnostics.MAX_TOAST_LENGTH)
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
            "noRequirements" to TestRecovery.noRequirementsMessage(long),
            "elsewhere" to TestRecovery.elsewhereMessage(long),
            "installed" to TestRecovery.installedButFailingMessage("a_very_long_top_level_package_name_that_goes_on_and_on_and_on.sub"),
        )
        for ((kind, msg) in messages) assertFitsAToast(kind, msg)
        // The meaning survives: the last part of a long dotted name is kept.
        assertTrue(messages.getValue("generic").contains("registry") || messages.getValue("generic").contains("part"))
    }

    @Test
    fun commonPackageNamesAreNotCut() {
        assertEquals("tensorflow is installed but fails to import. See above.", TestRecovery.installedButFailingMessage("tensorflow.keras"))
        assertEquals("Can't import matplotlib.pyplot. Is it in requirements.txt?", TestRecovery.genericMessage("matplotlib.pyplot"))
    }

    @Test
    fun everyInstallFailureFitsAToastWithTheLongestLabel() {
        val longLine = "Could not install packages due to an OSError: [Errno 28] No space left on device: '/data/data/x/y/z'"
        val cases = mapOf(
            "offline" to "WARNING: Retrying after connection broken by 'NewConnectionError'\nERROR: No matching distribution found for sympy",
            "notFound" to "ERROR: No matching distribution found for a-package-name-that-is-far-too-long-to-show==1.2.3",
            "detail" to "ERROR: $longLine",
            "exit" to "",
        )
        for (label in listOf("Run current file", "Install requirements")) {
            for ((kind, stderr) in cases) assertFitsAToast("$kind/$label", TestRecovery.installFailureMessage(1, null, stderr, label))
        }
        // The cut is in the middle, so the cause at the end of pip's line stays.
        assertTrue(TestRecovery.installFailureMessage(1, null, "ERROR: $longLine", "Run tests").endsWith("/x/y/z'"))
    }

    @Test
    fun aLinkBackToAnAncestorFolderIsNotFollowed() {
        val root = tmp.newFolder()
        write(root, "app/helpers.py")
        java.nio.file.Files.createSymbolicLink(File(root, "app/loop").toPath(), root.toPath())
        val search = TestRecovery.locations(root, "helpers")
        assertFalse(search.capped)
        assertEquals(listOf(File(root, "app/helpers.py")), search.matches)
        assertFalse(mayBeAPackage(root, "helpers"))
    }

    @Test
    fun aSearchThatHitsTheCapIsUnsure() {
        val root = tmp.newFolder()
        write(root, "main.py", *(1..20).map { "pkg/f$it.py" }.toTypedArray())
        assertFalse(TestRecovery.locations(root, "yaml", maxEntries = 50).capped)
        assertTrue(mayBeAPackage(root, "yaml", maxEntries = 50))
        assertTrue(TestRecovery.locations(root, "yaml", maxEntries = 10).capped)
        // Unsure: no install, as if a match might exist.
        assertFalse(mayBeAPackage(root, "yaml", maxEntries = 10))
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
        assertEquals("Install failed: Could not open requirements file", msg)
    }

    @Test
    fun aFailureThatEndsInNotesAndHintsShowsPipsErrorLine() {
        // The shape of pip's output when a package's metadata step fails.
        val stderr = """
            Collecting badpkg (from -r requirements.txt (line 1))
              Preparing metadata (pyproject.toml): finished with status 'error'
              error: subprocess-exited-with-error

              × Preparing metadata (pyproject.toml) did not run successfully.
              │ exit code: 1
              ╰─> [1 lines of output]
                  RuntimeError: no compiler
                  [end of output]

              note: This error originates from a subprocess, and is likely not a problem with pip.
            error: metadata-generation-failed

            × Encountered error while generating package metadata.
            ╰─> See above for output.

            note: This is an issue with the package mentioned above, not pip.
            hint: See above for details.
        """.trimIndent()
        assertEquals("Install failed: metadata-generation-failed", TestRecovery.installFailureMessage(1, null, stderr, "Run tests"))
    }

    @Test
    fun aFailedWheelBuildShowsTheLastErrorLine() {
        val stderr = "  note: This error originates from a subprocess, and is likely not a problem with pip.\n" +
            "  ERROR: Failed building wheel for numpy\n" +
            "Failed to build numpy\n" +
            "ERROR: ERROR: Failed to build installable wheels for some pyproject.toml based projects (numpy)"
        val msg = TestRecovery.installFailureMessage(1, null, stderr, "Run tests")
        // The second ERROR: is removed too, and the middle cut keeps the package name at the end.
        assertTrue(msg, msg.startsWith("Install failed: Failed to build "))
        assertTrue(msg, msg.endsWith("(numpy)"))
        assertFitsAToast("wheel", msg)
    }

    /** pip 25.3's stderr for a version conflict, which names [first] and [second] as requirements.txt gives them. */
    private fun conflictStderr(first: String, second: String) =
        "ERROR: Cannot install $first and $second because these package versions have conflicting dependencies.\n" +
            "ERROR: ResolutionImpossible: for help visit " +
            "https://pip.pypa.io/en/latest/topics/dependency-resolution/#dealing-with-dependency-conflicts\n"

    /** pip 25.3's stdout for a version conflict, with [causes] as its lines under "The conflict is caused by:". */
    private fun conflictStdout(vararg causes: String) = (
        listOf(
            "Collecting six (from -r requirements.txt (line 1))",
            "  Downloading six-1.17.0-py2.py3-none-any.whl.metadata (1.7 kB)",
            "INFO: pip is looking at multiple versions of flask to determine which version is compatible with " +
                "other requirements. This could take a while.",
            "",
            "The conflict is caused by:",
        ) + causes.map { "    $it" } + listOf(
            "",
            "Additionally, some packages in these conflicts have no matching distributions available for your environment:",
            "    werkzeug",
            "",
            "To fix this you could try to:",
            "1. loosen the range of package versions you've specified",
            "2. remove package versions to allow pip to attempt to solve the dependency conflict",
            "",
        )
        ).joinToString("\n")

    @Test
    fun aVersionConflictNamesThePackagesFromPipsStdout() {
        // requirements.txt: six, flask==3.1.0, werkzeug==2.0.0. stderr names flask only as its line in requirements.txt.
        val msg = TestRecovery.installFailureMessage(
            1, null, conflictStderr("-r requirements.txt (line 2)", "werkzeug==2.0.0"), "Run tests",
            conflictStdout("The user requested werkzeug==2.0.0", "flask 3.1.0 depends on Werkzeug>=3.1"),
        )
        assertEquals("Install failed: flask 3.1.0 depends on Werkzeug>=3.1", msg)
    }

    @Test
    fun aLongConflictLineIsCutAtTheEndSoBothPackageNamesStay() {
        // requirements.txt: requests==2.32.3, urllib3==1.20. A middle cut would drop urllib3.
        val msg = TestRecovery.installFailureMessage(
            1, null, conflictStderr("-r requirements.txt (line 1)", "urllib3==1.20"), "Run tests",
            conflictStdout("The user requested urllib3==1.20", "requests 2.32.3 depends on urllib3<3 and >=1.21.1"),
        )
        assertEquals("Install failed: requests 2.32.3 depends on urllib3<3 and \u2026", msg)
        assertFitsAToast("conflict", msg)
    }

    @Test
    fun aLongDependentPackageLeavesRoomForTheRequiredOne() {
        val msg = TestRecovery.installFailureMessage(
            1, null, conflictStderr("-r requirements.txt (line 1)", "werkzeug==2.0.0"), "Run tests",
            conflictStdout("a-package-with-a-very-long-name-for-a-test 10.20.30 depends on Werkzeug>=3.1"),
        )
        assertEquals("Install failed: a-package-with-a\u2026 depends on Werkzeug>=3.1", msg)
        assertFitsAToast("conflict", msg)
    }

    @Test
    fun withSeveralCausesTheFirstDependsOnLineIsShown() {
        val msg = TestRecovery.installFailureMessage(
            1, null, conflictStderr("pkg-a==1.0", "pkg-b==2.0"), "Run tests",
            conflictStdout("pkg-a 1.0 depends on six==1.15.0", "pkg-b 2.0 depends on six==1.16.0"),
        )
        assertEquals("Install failed: pkg-a 1.0 depends on six==1.15.0", msg)
    }

    @Test
    fun aConflictBetweenTwoPinsShowsBothPins() {
        // requirements.txt: six==1.15.0, six==1.16.0. pip has no "depends on" line, and its stderr line names both.
        val msg = TestRecovery.installFailureMessage(
            1, null, conflictStderr("six==1.15.0", "six==1.16.0"), "Run tests",
            conflictStdout("The user requested six==1.15.0", "The user requested six==1.16.0"),
        )
        assertEquals("Install failed: Cannot install six==1.15.0 and six==1.16.0", msg)
    }

    @Test
    fun withoutPipsStdoutAConflictShowsItsErrorLineNotTheHelpLink() {
        val msg = TestRecovery.installFailureMessage(1, null, conflictStderr("-r requirements.txt (line 2)", "werkzeug==2.0.0"), "Run tests")
        assertTrue(msg, msg.startsWith("Install failed: Cannot install -r req"))
        assertTrue(msg, msg.endsWith("werkzeug==2.0.0"))
        assertFitsAToast("conflict", msg)
    }

    @Test
    fun conflictLinesInStderrAreReadToo() {
        // For a pip, or a host, that puts the whole report in stderr.
        val msg = TestRecovery.installFailureMessage(
            1, null,
            conflictStderr("-r requirements.txt (line 2)", "werkzeug==2.0.0") +
                conflictStdout("The user requested werkzeug==2.0.0", "flask 3.1.0 depends on Werkzeug>=3.1"),
            "Run tests",
        )
        assertEquals("Install failed: flask 3.1.0 depends on Werkzeug>=3.1", msg)
    }

    @Test
    fun conflictLinesInStdoutAreIgnoredWhenStderrReportsNoConflict() {
        val msg = TestRecovery.installFailureMessage(
            1, null, "ERROR: Could not open requirements file", "Run tests",
            conflictStdout("flask 3.1.0 depends on Werkzeug>=3.1"),
        )
        assertEquals("Install failed: Could not open requirements file", msg)
    }

    @Test
    fun withNoErrorLineTheLastLineThatIsNotAnAsideIsShown() {
        val msg = TestRecovery.installFailureMessage(1, null, "Killed\nhint: See above for details.", "Run tests")
        assertEquals("Install failed: Killed", msg)
    }

    @Test
    fun offlineFailureGetsAnOfflineHint() {
        val stderr = "WARNING: Retrying (Retry(total=4)) after connection broken by 'NewConnectionError(Failed to establish a new connection)'\n" +
            "ERROR: No matching distribution found for sympy"
        val msg = TestRecovery.installFailureMessage(1, null, stderr, "Run tests")
        assertEquals("No internet. Connect, then tap Run tests again.", msg)
    }

    @Test
    fun unknownPackageSaysToCheckRequirements() {
        val msg = TestRecovery.installFailureMessage(1, null, "ERROR: No matching distribution found for sympyy", "Run tests")
        assertEquals("Can't find sympyy. Check requirements.txt.", msg)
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
