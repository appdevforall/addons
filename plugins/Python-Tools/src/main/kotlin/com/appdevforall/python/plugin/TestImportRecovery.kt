package com.appdevforall.python.plugin

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** How the requirements.txt install ended, without the host's command types so this can be unit tested. */
internal sealed class InstallOutcome {
    object Success : InstallOutcome()
    /** [bundled] holds the file names in the wheel folder pip was given. */
    class Failure(
        val exitCode: Int,
        val error: String?,
        val stderr: String,
        val stdout: String,
        val bundled: List<String> = emptyList(),
    ) : InstallOutcome()
    object Cancelled : InstallOutcome()
}

/**
 * What Run tests does when pytest can't load a test file because a module is missing (and the Run actions' install
 * after a missing dependency). The probe, install, notify, launch and clock are passed in, so a test can drive every
 * step: project check, claim, install, probe, message, and finish.
 *
 * [probe] is true or false when it settled whether the top-level module is installed, null when it could not tell.
 * [launch] starts a coroutine that must still run its body, and so its finish, if the scope is cancelled first.
 *
 * One recovery install (requirements.txt after a missing module) runs at a time, whichever project and action started
 * it: a failure while one runs is told to wait, and [isInstallingIn] tells the Terminal runs which project's is running.
 * The requirements sync on project open and the Install requirements action don't take part; pipLock orders them.
 */
internal class TestImportRecovery(
    private val tracker: TestRecovery.InstallTracker,
    private val probe: suspend (root: File, module: String) -> Boolean?,
    private val install: suspend (root: File) -> InstallOutcome,
    private val notify: (String) -> Unit,
    private val launch: (block: suspend () -> Unit) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /**
     * The project each running action started in, by action id; read and removed when the action ends. Two overlapping
     * runs of the same action share one entry (the later start wins); the host runs one at a time, so that is accepted.
     */
    private val startedRoots = ConcurrentHashMap<String, File>()

    /** When each action last passed in each project, so an install that ends after a passing run stays quiet. */
    private val lastPassAt = ConcurrentHashMap<String, Long>()

    /**
     * The project of the recovery install that is running, or null. Taken and given back with one atomic step each,
     * so two quick failures can't both start an install, and a second install can't replace the first.
     */
    private val installingIn = AtomicReference<File?>(null)

    /** True while a recovery install this started is running in [root]. */
    fun isInstallingIn(root: File): Boolean = installingIn.get() == root

    fun started(actionId: String, root: File?) {
        if (root != null) startedRoots[actionId] = root else startedRoots.remove(actionId)
    }

    /** The project the action started in; [current] only when no start was recorded. */
    fun ended(actionId: String, current: File?): File? = startedRoots.remove(actionId) ?: current

    fun passed(label: String, root: File) {
        lastPassAt[passKey(label, root)] = nanoTime()
    }

    private fun passKey(label: String, root: File) = "$label|${root.path}"

    /**
     * Acts on a missing module found while collecting tests in [root]. Only three cases name a path: the module's path
     * exists in the project folder, a submodule of a package there is missing, or it is there with its name in another
     * case. Nothing is installed when a `.py` file or a folder holding Python has the module's top name, or for the templates' `main`,
     * `app` and `config`. A top name that the project folder has only in another case is still installed for first,
     * since a package can have it, and named if the module is still missing or the install failed. One install runs per project, module and
     * requirements.txt content: a module pip didn't provide isn't installed again until requirements.txt changes, and an
     * installed one is checked again, and reinstalled if it is gone.
     */
    fun recover(error: CollectionImportError, root: File, label: String) {
        when (val found = TestRecovery.resolve(root, error.module)) {
            is TestRecovery.Resolution.Own -> return notify(TestRecovery.ownFileMessage(error.module, found.path))
            is TestRecovery.Resolution.MissingPart -> return notify(TestRecovery.missingPartMessage(error.module, found.path))
            is TestRecovery.Resolution.Case -> return notify(TestRecovery.caseMessage(error.module, found.name))
            null -> Unit
        }
        val search = TestRecovery.locations(root, error.module.substringBefore('.'))
        // Python code in the project has the name and may be the student's own, so nothing is installed. Which match is
        // meant can't be told (src/, another test folder), so no path is named.
        if (search.matches.isNotEmpty()) return notify(TestRecovery.elsewhereMessage(error.module))
        // `from Utils import f` with only utils.py: Python matches names exactly. pytest names the first part Python
        // couldn't find, so this is for a name without a dot (shop.Cart, in the student's own shop package, is resolve()'s).
        // The search names only matches in the project folder: `python -m pytest` imports from there, and a deeper one
        // may not be importable at all. Packages and students' modules both have lowercase names, so for `import pandas`
        // next to the student's Pandas.py the package is as likely, and the usual message stays; the templates' names are
        // the student's own files, so they are named whatever the case. A package can have the name in another case too
        // (Crypto, with the student's crypto.py); the case message then misleads, which is accepted as such names are rare.
        val case = search.caseMatches.firstOrNull()?.takeIf {
            '.' !in error.module && (error.module != error.module.lowercase() || error.module in TestRecovery.TEMPLATE_MODULES)
        }
        val caseMessage = case?.let { TestRecovery.caseMessage(error.module, it.name + if (it.isDirectory) "/" else "") }
        if (error.module in TestRecovery.TEMPLATE_MODULES) {
            return notify(caseMessage ?: TestRecovery.templateFileMessage(error.module))
        }
        // The module may be the student's own, renamed, so the usual message names both causes rather than say to add it.
        if (!File(root, "requirements.txt").isFile) return notify(caseMessage ?: TestRecovery.genericMessage(error.module))
        // An incomplete search (a big or deep project, an unreadable folder) can't rule out the student's own module,
        // but installing requirements.txt doesn't harm it, and the check after the install says when it's still missing.
        claimAndStart(error, root, label, recheck = true, caseMessage)
    }

    /** [caseMessage], when given, is shown for a module that is still missing after the install, or after a failed one. */
    private fun claimAndStart(error: CollectionImportError, root: File, label: String, recheck: Boolean, caseMessage: String?) {
        val key = "${root.path}:${error.module}"
        val stamp = TestRecovery.requirementsStamp(File(root, "requirements.txt"))
        when (val claim = tracker.claim(key, stamp)) {
            is TestRecovery.Claim.Claimed ->
                startInstall(root, label, error, caseMessage) { outcome ->
                    // pip reads requirements.txt after this tap, so an edit since may be what it installed. The outcome
                    // is then not kept for the old content, or changing the file back would skip pip for good.
                    val same = TestRecovery.requirementsStamp(File(root, "requirements.txt")) == stamp
                    tracker.finish(key, claim, outcome.takeIf { same })
                }
            TestRecovery.Claim.Installing -> notify(stillInstallingMessage(label))
            // pip already ran with this requirements.txt and didn't provide it; running pip again wouldn't either.
            TestRecovery.Claim.Tried -> notify(caseMessage ?: TestRecovery.genericMessage(error.module))
            is TestRecovery.Claim.Installed ->
                if (!recheck) {
                    notify(TestRecovery.installedButFailingMessage(error.module))
                } else {
                    // Installed earlier: make sure it still is (it may have been uninstalled or the environment reset).
                    launch {
                        when (probe(root, error.module)) {
                            true -> notify(TestRecovery.installedButFailingMessage(error.module))
                            false -> {
                                tracker.release(key, claim)
                                claimAndStart(error, root, label, recheck = false, caseMessage)
                            }
                            // Can't tell, so don't say it's installed; the record goes, and the next tap installs again.
                            null -> {
                                tracker.release(key, claim)
                                notify("Tap $label again.")
                            }
                        }
                    }
                }
        }
    }

    /**
     * Installs requirements.txt after a failure on a missing module; [label] names the button to tap again. [missing],
     * when known, is checked after a successful install: pip can succeed without installing it. [onFinished] runs
     * exactly once, last, whatever the outcome (even if cancelled before it starts, or not started because another
     * install is running), with the [TestRecovery.Outcome] to keep, or null when the next tap may try again.
     *
     * Returns false when there is no requirements.txt, so nothing was installed and the caller may go on: a Run tap
     * then still starts its run. True when the install started, or when another install runs and the student was told
     * to tap again once it is done.
     */
    fun installRequirements(
        root: File,
        label: String,
        missing: CollectionImportError? = null,
        onFinished: (TestRecovery.Outcome?) -> Unit = {},
    ): Boolean {
        if (!File(root, "requirements.txt").exists()) {
            onFinished(null)
            // No label: "Run current file failed: ..." would not fit a toast.
            notify("A package is missing, and there is no requirements.txt.")
            return false
        }
        startInstall(root, label, missing, null, onFinished)
        return true
    }

    /**
     * [caseMessage], when given, replaces the generic message for a [missing] module the install didn't provide, and
     * follows the failure message when the install fails: renaming the file needs no network.
     */
    private fun startInstall(
        root: File,
        label: String,
        missing: CollectionImportError?,
        caseMessage: String?,
        onFinished: (TestRecovery.Outcome?) -> Unit,
    ) {
        if (!installingIn.compareAndSet(null, root)) {
            onFinished(null)
            notify(stillInstallingMessage(label))
            return
        }
        try {
            notify("Missing dependencies — installing from requirements.txt…")
        } catch (t: Throwable) {
            // Not started: give the place back, or every later install would be told to wait.
            installingIn.compareAndSet(root, null)
            onFinished(null)
            throw t
        }
        val startedAt = nanoTime()
        launch {
            var kept: TestRecovery.Outcome? = null
            try {
                when (val outcome = install(root)) {
                    is InstallOutcome.Success -> {
                        val found = if (missing == null) true else probe(root, missing.module)
                        // A tap that passed while pip was unpacking needs no "tap again".
                        val passedMeanwhile = lastPassAt[passKey(label, root)]?.let { it - startedAt > 0 } ?: false
                        when {
                            // Kept, so a later tap says so again without rerunning pip for the same requirements.txt.
                            found == false && missing != null -> {
                                kept = TestRecovery.Outcome.TRIED
                                notify(caseMessage ?: TestRecovery.genericMessage(missing.module))
                            }
                            // The check couldn't tell, or (a dotted name) checked only the top-level package: the next
                            // run is the check. Kept as tried, so if it fails the same way, pip doesn't run again for
                            // this requirements.txt, and the failure isn't blamed on an installed package.
                            found == null || missing != null && '.' in missing.module -> {
                                kept = TestRecovery.Outcome.TRIED
                                if (!passedMeanwhile) notify("Tap $label again.")
                            }
                            else -> {
                                kept = TestRecovery.Outcome.INSTALLED
                                if (!passedMeanwhile) notify("Dependencies installed. Tap $label again.")
                            }
                        }
                    }
                    is InstallOutcome.Failure -> {
                        notify(
                            TestRecovery.installFailureMessage(
                                outcome.exitCode, outcome.error, outcome.stderr, label, outcome.stdout, outcome.bundled,
                            ),
                        )
                        if (caseMessage != null) notify(caseMessage)
                    }
                    InstallOutcome.Cancelled -> Unit
                }
            } finally {
                // Given back before onFinished releases the module's claim, so a tap that claims it next isn't told to wait.
                installingIn.compareAndSet(root, null)
                onFinished(kept)
            }
        }
    }

    companion object {
        /**
         * For a tap while an install runs. It doesn't promise "Dependencies installed": a dotted module, a failed or
         * cancelled install, and a run that passed meanwhile all end without it. Fits a toast with every button name.
         */
        fun stillInstallingMessage(label: String): String = "Still installing. Tap $label again when done."
    }
}
