package com.appdevforall.python.plugin

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** How the requirements.txt install ended, without the host's command types so this can be unit tested. */
internal sealed class InstallOutcome {
    object Success : InstallOutcome()
    class Failure(val exitCode: Int, val error: String?, val stderr: String, val stdout: String) : InstallOutcome()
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
     * Acts on a missing module found while collecting tests in [root]. Only two cases name a path: the module's path
     * exists in the project folder, or a submodule of a package there is missing. A requirements.txt install runs only
     * when nothing in the project has the module's top name, so it can only be a package. One install runs per project
     * and module; the key is released when the module still isn't installed, and an installed key is tried again once
     * requirements.txt changes or the module is gone.
     */
    fun recover(error: CollectionImportError, root: File, label: String) {
        when (val found = TestRecovery.resolve(root, error.module)) {
            is TestRecovery.Resolution.Own -> return notify(TestRecovery.ownFileMessage(error.module, found.path))
            is TestRecovery.Resolution.MissingPart -> return notify(TestRecovery.missingPartMessage(error.module, found.path))
            null -> Unit
        }
        val search = TestRecovery.locations(root, error.module.substringBefore('.'))
        // Something in the project has the name and may be the student's own, so nothing is installed. Which match is
        // meant can't be told (src/, another test folder, a data folder), so no path is named.
        if (search.matches.isNotEmpty()) return notify(TestRecovery.elsewhereMessage(error.module))
        // A search that hit its cap can't tell whether the module is the student's, so nothing is installed.
        if (search.capped) return notify(TestRecovery.genericMessage(error.module))
        if (!File(root, "requirements.txt").isFile) return notify(TestRecovery.noRequirementsMessage(error.module))
        claimAndStart(error, root, label, recheck = true)
    }

    private fun claimAndStart(error: CollectionImportError, root: File, label: String, recheck: Boolean) {
        val key = "${root.path}:${error.module}"
        val stamp = TestRecovery.requirementsStamp(File(root, "requirements.txt"))
        when (tracker.claim(key, stamp)) {
            TestRecovery.Claim.CLAIMED ->
                startInstall(root, label, error) { installed -> tracker.finish(key, stamp, installed) }
            TestRecovery.Claim.INSTALLING -> notify("Still installing. Tap $label again when it finishes.")
            TestRecovery.Claim.INSTALLED ->
                if (!recheck) {
                    notify(TestRecovery.installedButFailingMessage(error.module))
                } else {
                    // Installed earlier: make sure it still is (it may have been uninstalled or the environment reset).
                    launch {
                        if (probe(root, error.module) == false) {
                            tracker.finish(key, stamp, false)
                            claimAndStart(error, root, label, recheck = false)
                        } else {
                            notify(TestRecovery.installedButFailingMessage(error.module))
                        }
                    }
                }
        }
    }

    /**
     * Installs requirements.txt after a failure on a missing module; [label] names the button to tap again. [missing],
     * when known, is checked after a successful install: pip can succeed without installing it. [onFinished] runs
     * exactly once, last, whatever the outcome (even if cancelled before it starts, or not started because another
     * install is running), with true only when the install succeeded and the module is now installed.
     */
    fun installRequirements(
        root: File,
        label: String,
        missing: CollectionImportError? = null,
        onFinished: (installed: Boolean) -> Unit = {},
    ) {
        if (!File(root, "requirements.txt").exists()) {
            onFinished(false)
            // No label: "Run current file failed: ..." would not fit a toast.
            notify("A package is missing, and there is no requirements.txt.")
            return
        }
        startInstall(root, label, missing, onFinished)
    }

    private fun startInstall(root: File, label: String, missing: CollectionImportError?, onFinished: (Boolean) -> Unit) {
        if (!installingIn.compareAndSet(null, root)) {
            onFinished(false)
            notify(stillInstallingMessage(label))
            return
        }
        try {
            notify("Missing dependencies — installing from requirements.txt…")
        } catch (t: Throwable) {
            // Not started: give the place back, or every later install would be told to wait.
            installingIn.compareAndSet(root, null)
            onFinished(false)
            throw t
        }
        val startedAt = nanoTime()
        launch {
            var installed = false
            try {
                when (val outcome = install(root)) {
                    is InstallOutcome.Success -> {
                        val found = if (missing == null) true else probe(root, missing.module)
                        // A tap that passed while pip was unpacking needs no "tap again".
                        val passedMeanwhile = lastPassAt[passKey(label, root)]?.let { it - startedAt > 0 } ?: false
                        when {
                            found == false && missing != null ->
                                notify(TestRecovery.genericMessage(missing.module))
                            // Unsettled check: not recorded as installed, so a later tap can try again.
                            found == null -> if (!passedMeanwhile) notify("Tap $label again.")
                            // Only the top-level package was looked up, so a dotted import isn't confirmed.
                            missing != null && '.' in missing.module -> {
                                installed = true
                                if (!passedMeanwhile) notify("Tap $label again.")
                            }
                            else -> {
                                installed = true
                                if (!passedMeanwhile) notify("Dependencies installed. Tap $label again.")
                            }
                        }
                    }
                    is InstallOutcome.Failure ->
                        notify(TestRecovery.installFailureMessage(outcome.exitCode, outcome.error, outcome.stderr, label, outcome.stdout))
                    InstallOutcome.Cancelled -> Unit
                }
            } finally {
                // Given back before onFinished releases the module's claim, so a tap that claims it next isn't told to wait.
                installingIn.compareAndSet(root, null)
                onFinished(installed)
            }
        }
    }

    companion object {
        /** For a failure while another install is running. */
        fun stillInstallingMessage(label: String): String =
            "Still installing dependencies. Tap $label again when it says \"Dependencies installed\"."
    }
}
