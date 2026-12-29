package com.appdevforall.python.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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

    private fun caseMatches(root: File, name: String) =
        TestRecovery.locations(root, name).caseMatches.map { it.relativeTo(root).path }

    @Test
    fun aNameThatDiffersOnlyInCaseIsACaseMatchNotAMatch() {
        val root = tmp.newFolder()
        write(root, "utils.py", "tests/Helpers.py", "Shop/__init__.py", "Models/user.py", "Data/scores.csv")
        assertTrue(mayBeAPackage(root, "Utils"))
        assertEquals(listOf("utils.py"), caseMatches(root, "Utils"))
        // Only the project folder is searched for them.
        assertEquals(emptyList<String>(), caseMatches(root, "helpers"))
        // A regular package, and a folder holding Python files (a namespace package), can be imported.
        assertEquals(listOf("Shop"), caseMatches(root, "shop"))
        assertEquals(listOf("Models"), caseMatches(root, "models"))
        // A folder with no Python file in it can't, so it isn't the module the student meant.
        assertEquals(emptyList<String>(), caseMatches(root, "data"))
        // An exact name is a match, not a case match.
        assertEquals(emptyList<String>(), caseMatches(root, "utils"))
    }

    @Test
    fun aCaseMatchInsideAVenvOrBuildOutputDoesNotCount() {
        val root = tmp.newFolder()
        write(root, ".venv/lib/Yaml.py", "Env/pyvenv.cfg", "Env/tool.py", "build/lib/Cart.py")
        assertEquals(emptyList<String>(), caseMatches(root, "yaml"))
        assertEquals(emptyList<String>(), caseMatches(root, "env"))
        assertEquals(emptyList<String>(), caseMatches(root, "cart"))
    }

    @Test
    fun aPyEndingInCapitalsIsNotAModule() {
        // Python looks for .py exactly, so renaming UTILS.PY's stem wouldn't make it importable.
        val root = tmp.newFolder()
        write(root, "UTILS.PY")
        assertEquals(emptyList<String>(), caseMatches(root, "utils"))
    }

    @Test
    fun aFolderHoldingOnlyAFolderNamedLikeAPyFileIsNotACaseMatch() {
        val root = tmp.newFolder()
        File(root, "Scripts/old.py").mkdirs()
        assertEquals(emptyList<String>(), caseMatches(root, "scripts"))
    }

    @Test
    fun aSkippedFolderThatIsAPackageAndAFolderHoldingASubpackageAreCaseMatches() {
        val root = tmp.newFolder()
        write(root, "Env/pyvenv.cfg", "Env/__init__.py", "Shop/cart/__init__.py")
        assertEquals(listOf("Env"), caseMatches(root, "env"))
        assertEquals(listOf("Shop"), caseMatches(root, "shop"))
    }

    @Test
    fun aCaseMatchFoundBeforeTheCapIsKept() {
        val root = tmp.newFolder()
        write(root, "Utils.py", "a.txt", "b.txt", "c.txt")
        val search = TestRecovery.locations(root, "utils", maxEntries = 2)
        assertTrue(search.incomplete)
        assertEquals(listOf(File(root, "Utils.py")), search.caseMatches)
    }

    @Test
    fun aSubmoduleInAnotherCaseResolvesToItsName() {
        val root = tmp.newFolder()
        write(root, "shop/__init__.py", "shop/cart.py", "shop/Sub/__init__.py")
        assertEquals("cart.py", (TestRecovery.resolve(root, "shop.Cart") as? TestRecovery.Resolution.Case)?.name)
        assertEquals("Sub/", (TestRecovery.resolve(root, "shop.sub.x") as? TestRecovery.Resolution.Case)?.name)
        // A module can't hold a submodule, so cart.py isn't what shop.Cart.x meant: unsure, as for shop.cart.x.
        assertNull(TestRecovery.resolve(root, "shop.Cart.x"))
        assertNull(TestRecovery.resolve(root, "shop.cart.x"))
    }

    @Test
    fun onlyTheProjectFolderIsSearchedForCaseMatches() {
        // python -m pytest imports from the project folder; a deeper match may not be importable, and isn't named.
        val root = tmp.newFolder()
        write(root, "a/UTILS.py", "b/c/uTils.py", "uTILS.py", "Utils.py")
        assertEquals(listOf("Utils.py", "uTILS.py"), caseMatches(root, "utils"))
    }

    @Test
    fun aNearNameThatIsNotAModuleLeavesAMissingPartUnsure() {
        // CART.PY isn't a module, but shared storage treats cart.py as the same file, so "cart.py is missing" won't do.
        val root = tmp.newFolder()
        write(root, "shop/__init__.py", "shop/CART.PY", "store/__init__.py", "store/Cart/data.txt")
        assertNull(TestRecovery.resolve(root, "shop.cart"))
        assertNull(TestRecovery.resolve(root, "store.cart"))
        assertEquals("store/items.py", (TestRecovery.resolve(root, "store.items") as TestRecovery.Resolution.MissingPart).path)
    }

    @Test
    fun aBigFolderIsJudgedByItsFirstFolders() {
        val root = tmp.newFolder()
        (0 until 60).forEach { File(root, "Data/d%02d".format(it)).mkdirs() }
        write(root, "Data/d59/__init__.py")
        assertEquals(emptyList<String>(), caseMatches(root, "data"))
        write(root, "Data/d00/__init__.py")
        assertEquals(listOf("Data"), caseMatches(root, "data"))
    }

    @Test
    fun theCaseMessageNamesTheFileAndFitsAToast() {
        assertEquals("Can't import Utils. Match the case of utils.py.", TestRecovery.caseMessage("Utils", "utils.py"))
        assertEquals("Can't import shop.cart. Match the case of Shop/.", TestRecovery.caseMessage("shop.cart", "Shop/"))
        assertFitsAToast("case", TestRecovery.caseMessage("Utils", "utils.py"))
        // The name to rename or retype is kept whole; the long module is cut.
        val long = TestRecovery.caseMessage("app.services.payments.providers.pay_gateway", "pay_gateway.py")
        assertTrue(long, long.endsWith("Match the case of pay_gateway.py."))
        assertFitsAToast("caseLong", long)
    }

    /** Nothing in the project has the top name, and the search saw the whole project. */
    private fun mayBeAPackage(root: File, module: String, maxEntries: Int = TestRecovery.MAX_ENTRIES): Boolean =
        TestRecovery.locations(root, module.substringBefore('.'), maxEntries).let { !it.incomplete && it.matches.isEmpty() }

    @Test
    fun theGenericMessageFitsAToast() {
        val msg = TestRecovery.genericMessage("helpers")
        assertEquals("Missing helpers. Check its name or requirements.txt.", msg)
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
            "elsewhere" to TestRecovery.elsewhereMessage(long),
            "case" to TestRecovery.caseMessage(long, "Sqlalchemy_with_a_very_long_folder_name/"),
            "installed" to TestRecovery.installedButFailingMessage("a_very_long_top_level_package_name_that_goes_on_and_on_and_on.sub"),
            "templateMain" to TestRecovery.templateFileMessage("main"),
            "templateApp" to TestRecovery.templateFileMessage("app"),
            "templateConfig" to TestRecovery.templateFileMessage("config"),
        )
        for ((kind, msg) in messages) assertFitsAToast(kind, msg)
        // The meaning survives: the last part of a long dotted name is kept.
        assertTrue(messages.getValue("generic").contains("registry") || messages.getValue("generic").contains("part"))
    }

    @Test
    fun commonPackageNamesAreNotCut() {
        assertEquals("tensorflow is installed but fails to import. See above.", TestRecovery.installedButFailingMessage("tensorflow.keras"))
        assertEquals("Missing tensorflow. Check its name or requirements.txt.", TestRecovery.genericMessage("tensorflow"))
        assertEquals("Missing numpy.linalg. Check its name or requirements.txt.", TestRecovery.genericMessage("numpy.linalg"))
    }

    @Test
    fun everyInstallFailureFitsAToastWithTheLongestLabel() {
        val longLine = "Could not install packages due to an OSError: [Errno 28] No space left on device: '/data/data/x/y/z'"
        val cases = mapOf(
            "offline" to pipOffline("sympy"),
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
        // Not entered, so not searched: incomplete, though the walk ends.
        assertTrue(search.incomplete)
        assertEquals(listOf(File(root, "app/helpers.py")), search.matches)
        assertFalse(mayBeAPackage(root, "helpers"))
    }

    @Test
    fun aSearchThatHitsTheCapIsUnsure() {
        val root = tmp.newFolder()
        write(root, "main.py", *(1..20).map { "pkg/f$it.py" }.toTypedArray())
        assertFalse(TestRecovery.locations(root, "yaml", maxEntries = 50).incomplete)
        assertTrue(mayBeAPackage(root, "yaml", maxEntries = 50))
        assertTrue(TestRecovery.locations(root, "yaml", maxEntries = 10).incomplete)
        assertFalse(mayBeAPackage(root, "yaml", maxEntries = 10))
    }

    @Test
    fun aFolderThatCantBeListedMakesTheSearchIncomplete() {
        val root = tmp.newFolder()
        write(root, "main.py", "data/a.csv", "locked/helpers.py")
        val locked = File(root, "locked")
        assertFalse(TestRecovery.locations(root, "helpers").incomplete)
        lock(locked)
        try {
            val search = TestRecovery.locations(root, "helpers")
            assertTrue(search.incomplete)
            assertTrue(search.matches.isEmpty())
        } finally {
            locked.setReadable(true)
        }
        // An empty folder lists as empty, which isn't a failure.
        File(root, "empty").mkdir()
        assertFalse(TestRecovery.locations(root, "helpers").incomplete)
    }

    @Test
    fun aFolderTooDeepToEnterMakesTheSearchIncomplete() {
        val root = tmp.newFolder()
        val eleven = (1..11).joinToString("/") { "d$it" }
        write(root, "$eleven/x.txt")
        // Folders 1 to 11 levels down are searched in full.
        assertFalse(TestRecovery.locations(root, "helpers").incomplete)
        write(root, "$eleven/d12/helpers.py")
        val search = TestRecovery.locations(root, "helpers")
        assertTrue(search.incomplete)
        assertTrue(search.matches.isEmpty())
    }

    /** Makes [dir] unlistable, or skips the test where that can't be done (root can list any folder). */
    private fun lock(dir: File) {
        dir.setReadable(false)
        if (dir.listFiles() != null) {
            dir.setReadable(true)
            assumeTrue("can't make a folder unreadable here (running as root?)", false)
        }
    }

    @Test
    fun aMissingPartIsNotReportedWhenAFolderCantBeListed() {
        val root = tmp.newFolder()
        write(root, "shop/__init__.py", "locked/notes.txt")
        val locked = File(root, "locked")
        assertTrue(TestRecovery.resolve(root, "shop.crat") is TestRecovery.Resolution.MissingPart)
        lock(locked)
        try {
            // locked/ may hold another shop, so which part is missing can't be told.
            assertNull(TestRecovery.resolve(root, "shop.crat"))
        } finally {
            locked.setReadable(true)
        }
    }

    @Test
    fun aStampOfAFileThatCantBeReadIsEmptyNotAnError() {
        val root = tmp.newFolder()
        assertEquals("", TestRecovery.requirementsStamp(File(root, "requirements.txt")))
        File(root, "requirements.txt").mkdir()
        assertEquals("", TestRecovery.requirementsStamp(File(root, "requirements.txt")))
    }

    @Test
    fun aMissingPartIsNotReportedWhenTheSearchHitsTheCap() {
        val root = tmp.newFolder()
        write(root, "shop/__init__.py", *(1..20).map { "other/f$it.py" }.toTypedArray())
        assertTrue(TestRecovery.resolve(root, "shop.crat") is TestRecovery.Resolution.MissingPart)
        assertNull(TestRecovery.resolve(root, "shop.crat", maxEntries = 5))
    }

    private fun TestRecovery.InstallTracker.claimed(key: String, stamp: String): TestRecovery.Claim.Claimed =
        claim(key, stamp) as TestRecovery.Claim.Claimed

    @Test
    fun installTrackerRunsOneInstallPerKey() {
        val t = TestRecovery.InstallTracker()
        val c = t.claimed("k", "1")
        assertSame(TestRecovery.Claim.Installing, t.claim("k", "1"))
        t.finish("k", c, TestRecovery.Outcome.INSTALLED)
        assertTrue(t.claim("k", "1") is TestRecovery.Claim.Installed)
    }

    @Test
    fun installedKeyRetriesWhenRequirementsChange() {
        val t = TestRecovery.InstallTracker()
        t.finish("k", t.claimed("k", "1"), TestRecovery.Outcome.INSTALLED)
        t.claimed("k", "2")
        assertSame(TestRecovery.Claim.Installing, t.claim("k", "2"))
    }

    @Test
    fun aTriedKeyStaysUntilRequirementsChange() {
        val t = TestRecovery.InstallTracker()
        t.finish("k", t.claimed("k", "1"), TestRecovery.Outcome.TRIED)
        assertSame(TestRecovery.Claim.Tried, t.claim("k", "1"))
        assertSame(TestRecovery.Claim.Tried, t.claim("k", "1"))
        t.claimed("k", "2")
    }

    @Test
    fun notInstalledReleasesTheKey() {
        val t = TestRecovery.InstallTracker()
        t.finish("k", t.claimed("k", "1"), null)
        t.claimed("k", "1")
    }

    @Test
    fun aStaleReleaseLeavesANewerClaim() {
        val t = TestRecovery.InstallTracker()
        t.finish("k", t.claimed("k", "A"), TestRecovery.Outcome.INSTALLED)
        val seen = t.claim("k", "A") as TestRecovery.Claim.Installed
        // requirements.txt changed and another tap claimed the key while the recheck ran.
        val newer = t.claimed("k", "B")
        t.release("k", seen)
        assertSame(TestRecovery.Claim.Installing, t.claim("k", "B"))
        t.finish("k", newer, TestRecovery.Outcome.INSTALLED)
        assertTrue(t.claim("k", "B") is TestRecovery.Claim.Installed)
        // Equal stamps: B installed again after a release. Releasing the first record leaves the second.
        val first = t.claim("k", "B") as TestRecovery.Claim.Installed
        t.release("k", first)
        t.finish("k", t.claimed("k", "B"), TestRecovery.Outcome.INSTALLED)
        t.release("k", first)
        val second = t.claim("k", "B")
        assertTrue(second is TestRecovery.Claim.Installed)
        t.release("k", second as TestRecovery.Claim.Installed)
        t.claimed("k", "B")
    }

    @Test
    fun aFinishForAReleasedClaimChangesNothing() {
        val t = TestRecovery.InstallTracker()
        val first = t.claimed("k", "1")
        t.finish("k", first, null)
        val second = t.claimed("k", "1")
        t.finish("k", first, TestRecovery.Outcome.INSTALLED)
        assertSame(TestRecovery.Claim.Installing, t.claim("k", "1"))
        t.finish("k", second, TestRecovery.Outcome.TRIED)
        assertSame(TestRecovery.Claim.Tried, t.claim("k", "1"))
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

    /** One of pip 25.3's retry warnings; [total] is the retries left, 0 on its last try. */
    private fun pipRetry(total: Int, cause: String, pkg: String) =
        "WARNING: Retrying (Retry(total=$total, connect=None, read=None, redirect=None, status=None)) " +
            "after connection broken by '$cause': /simple/$pkg/\n"

    private fun noConnection() =
        "NewConnectionError('<pip._vendor.urllib3.connection.HTTPSConnection object at 0x79105951ef00>: " +
            "Failed to establish a new connection: [Errno -2] Name or service not known')"

    private fun readTimeout() =
        "ReadTimeoutError(\"HTTPSConnectionPool(host='pypi.org', port=443): Read timed out. (read timeout=15)\")"

    /** pip 25.3's stderr with no network: five retries, then it finds no version. */
    private fun pipOffline(pkg: String) =
        (4 downTo 0).joinToString("") { pipRetry(it, noConnection(), pkg) } +
            "ERROR: Could not find a version that satisfies the requirement $pkg (from versions: none)\n" +
            "ERROR: No matching distribution found for $pkg\n"

    @Test
    fun offlineFailureGetsAnOfflineHint() {
        val msg = TestRecovery.installFailureMessage(1, null, pipOffline("sympy"), "Run tests")
        assertEquals("No internet. Connect, then tap Run tests again.", msg)
    }

    /** pip's line when six's index page loaded but has no version 9.9 (pip 25.1.1 lists every version it found). */
    private val sixHasNoVersion99 =
        "ERROR: Could not find a version that satisfies the requirement six==9.9 (from versions: " +
            "0.9.0, 0.9.1, 0.9.2, 1.0b1, 1.0.0, 1.1.0, 1.2.0, 1.3.0, 1.4.0, 1.4.1, 1.5.0, 1.5.1, 1.5.2, 1.6.0, " +
            "1.6.1, 1.7.0, 1.7.1, 1.7.2, 1.7.3, 1.8.0, 1.9.0, 1.10.0, 1.11.0, 1.12.0, 1.13.0, 1.14.0, 1.15.0, " +
            "1.16.0, 1.17.0)\n"

    @Test
    fun aRetryThatWorkedIsNotOffline() {
        // pip 25.3 after one timed-out request that worked on the retry, for a version that doesn't exist.
        val stderr = pipRetry(4, readTimeout(), "six") + sixHasNoVersion99 +
            "ERROR: No matching distribution found for six==9.9\n"
        assertEquals("Can't find six==9.9. Check requirements.txt.", TestRecovery.installFailureMessage(1, null, stderr, "Run tests"))
        val build = pipRetry(4, readTimeout(), "numpy") + pipRetry(3, noConnection(), "numpy") +
            "ERROR: Failed to build installable wheels for some pyproject.toml based projects (numpy)\n"
        val msg = TestRecovery.installFailureMessage(1, null, build, "Run tests")
        assertTrue(msg, msg.startsWith("Install failed: Failed to build") && msg.endsWith("(numpy)"))
    }

    @Test
    fun aConnectTimeoutIsOffline() {
        // Packets dropped: urllib3's text matches no "Connection timed out".
        val timeout = "ConnectTimeoutError(<pip._vendor.urllib3.connection.HTTPSConnection object at 0x7f00>, " +
            "'Connection to pypi.org timed out. (connect timeout=15)')"
        val stderr = (4 downTo 0).joinToString("") { pipRetry(it, timeout, "flask") } +
            "ERROR: Could not find a version that satisfies the requirement flask (from versions: none)\n" +
            "ERROR: No matching distribution found for flask\n"
        assertEquals("No internet. Connect, then tap Run tests again.", TestRecovery.installFailureMessage(1, null, stderr, "Run tests"))
    }

    @Test
    fun aLastRetryThatWorkedForAnotherPackageIsNotOffline() {
        // flask's page loaded on the last try; the failure is a typo in another requirement.
        val stderr = (4 downTo 0).joinToString("") { pipRetry(it, noConnection(), "flask") } +
            "ERROR: Could not find a version that satisfies the requirement reqeusts (from versions: none)\n" +
            "ERROR: No matching distribution found for reqeusts\n"
        assertEquals("Can't find reqeusts. Check requirements.txt.", TestRecovery.installFailureMessage(1, null, stderr, "Run tests"))
    }

    @Test
    fun aLastRetryThatLoadedThePageIsNotOffline() {
        // Four retries failed and the last try loaded six's page: pip lists its versions, so it wasn't offline.
        val stderr = (4 downTo 0).joinToString("") { pipRetry(it, noConnection(), "six") } + sixHasNoVersion99 +
            "ERROR: No matching distribution found for six==9.9\n"
        assertEquals("Can't find six==9.9. Check requirements.txt.", TestRecovery.installFailureMessage(1, null, stderr, "Run tests"))
    }

    @Test
    fun aLastRetryThatWorkedBeforeAConflictIsNotOffline() {
        val stderr = (4 downTo 0).joinToString("") { pipRetry(it, noConnection(), "six") } +
            "ERROR: Cannot install six==1.15.0 and six==1.16.0 because these package versions have conflicting dependencies.\n"
        val msg = TestRecovery.installFailureMessage(1, null, stderr, "Run tests")
        assertTrue(msg, msg.startsWith("Install failed: "))
    }

    /** pip 25.3's stderr for [requirement] after five failed retries, with [versions] found in the wheel folder or on the page. */
    private fun pipNotFoundAfterLastRetry(pkg: String, requirement: String, versions: String) =
        (4 downTo 0).joinToString("") { pipRetry(it, noConnection(), pkg) } +
            "ERROR: Could not find a version that satisfies the requirement $requirement (from versions: $versions)\n" +
            "ERROR: No matching distribution found for $requirement\n"

    private val wheels = listOf("flask-3.1.3-py3-none-any.whl", "markupsafe-3.0.3.tar.gz", "typing_extensions-4.16.0-py3-none-any.whl")

    @Test
    fun offlineWithABundledPackageAtAnotherVersionIsOffline() {
        // With no index page, pip still lists the wheel folder's version.
        for ((pkg, requirement, version) in listOf(
            Triple("flask", "flask==3.0.0", "3.1.3"),
            Triple("markupsafe", "MarkupSafe==2.0.0", "3.0.3"),
            Triple("typing-extensions", "typing_extensions==4.0.0", "4.16.0"),
        )) {
            val stderr = pipNotFoundAfterLastRetry(pkg, requirement, version)
            assertEquals(
                "No internet. Connect, then tap Run tests again.",
                TestRecovery.installFailureMessage(1, null, stderr, "Run tests", bundled = wheels),
            )
        }
    }

    @Test
    fun aLastRetryThatLoadedABundledPackagesPageIsNotOffline() {
        // 3.0.2 isn't bundled, so it came from the index page: the last try worked, and the version is wrong.
        val stderr = pipNotFoundAfterLastRetry("flask", "flask==3.0.0", "3.0.2, 3.1.3")
        assertEquals(
            "Can't find flask==3.0.0. Check requirements.txt.",
            TestRecovery.installFailureMessage(1, null, stderr, "Run tests", bundled = wheels),
        )
    }

    @Test
    fun theIndexNameMatchesPipsSpelling() {
        // pip's URL for "Flask_SQLAlchemy>=3" is /simple/flask-sqlalchemy/.
        val stderr = (4 downTo 0).joinToString("") { pipRetry(it, noConnection(), "flask-sqlalchemy") } +
            "ERROR: Could not find a version that satisfies the requirement Flask_SQLAlchemy>=3 (from versions: none)\n" +
            "ERROR: No matching distribution found for Flask_SQLAlchemy>=3\n"
        assertEquals("No internet. Connect, then tap Run tests again.", TestRecovery.installFailureMessage(1, null, stderr, "Run tests"))
    }

    @Test
    fun aNetworkErrorInTheFailingLineIsOffline() {
        val stderr = "ERROR: Could not install packages due to an OSError: HTTPSConnectionPool(host='files.pythonhosted.org', " +
            "port=443): Max retries exceeded with url: /packages/x.whl (Caused by ${noConnection()})\n"
        assertEquals("No internet. Connect, then tap Run tests again.", TestRecovery.installFailureMessage(1, null, stderr, "Run tests"))
    }

    @Test
    fun aDownloadCutOffPartwayIsOffline() {
        // pip 25.3, for a connection closed partway and (with the "timed out" lines) for one that stalled.
        for (stalled in listOf("", "  WARNING: Connection timed out while downloading.\n")) {
            val stderr = (1..5).joinToString("") {
                "$stalled  WARNING: Attempting to resume incomplete download (1000 kB/3.0 MB, attempt $it)\n"
            } + stalled + """
                error: incomplete-download

                × Download failed after 6 attempts because not enough bytes were received (1000 kB/3.0 MB)
                ╰─> URL: https://files.pythonhosted.org/packages/flask-3.0.2-py3-none-any.whl

                note: This is an issue with network connectivity, not pip.
                hint: Use --resume-retries to configure resume attempt limit.
            """.trimIndent()
            assertEquals("No internet. Connect, then tap Run tests again.", TestRecovery.installFailureMessage(1, null, stderr, "Run tests"))
        }
    }

    /** pip 25.3's stderr when an exception it doesn't handle ends it: a traceback (shortened here), then [last]. */
    private fun pipCrash(last: String) = """
        ERROR: Exception:
        Traceback (most recent call last):
          File "/usr/lib/python3.12/site-packages/pip/_internal/cli/base_command.py", line 107, in _run_wrapper
            status = _inner_run()
          File "/usr/lib/python3.12/site-packages/pip/_vendor/urllib3/response.py", line 455, in _error_catcher
            raise ProtocolError("Connection broken: %r" % e, e)
    """.trimIndent() + "\n$last\n"

    @Test
    fun aConnectionResetDuringADownloadIsOffline() {
        val reset = "(\"Connection broken: ConnectionResetError(104, 'Connection reset by peer')\", " +
            "ConnectionResetError(104, 'Connection reset by peer'))"
        for (stderr in listOf(
            pipCrash("pip._vendor.urllib3.exceptions.ProtocolError: $reset"),
            // The same while an index page loads.
            "ERROR: Could not install packages due to an OSError: $reset\n",
        )) {
            assertEquals("No internet. Connect, then tap Run tests again.", TestRecovery.installFailureMessage(2, null, stderr, "Run tests"))
        }
    }

    @Test
    fun aCrashThatIsNotTheNetworkShowsItsLastLine() {
        val msg = TestRecovery.installFailureMessage(2, null, pipCrash("AssertionError: bad state"), "Run tests")
        assertEquals("Install failed: AssertionError: bad state", msg)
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
