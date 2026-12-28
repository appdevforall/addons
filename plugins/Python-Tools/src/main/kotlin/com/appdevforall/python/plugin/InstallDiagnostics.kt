package com.appdevforall.python.plugin

/**
 * Turns the output of the apt install script into a message for the student. Pure string logic with
 * no Android or plugin-API types, so it can be unit-tested on the JVM.
 */
internal object InstallDiagnostics {

    /** What `notify` puts in front of every toast. */
    const val TOAST_PREFIX = "Python Tools: "

    /** Longest whole toast, prefix included: Android 12 and later cut text toasts to two lines. */
    const val MAX_TOAST_LENGTH = 72

    /** Longest message body that fits a toast once the prefix is added. */
    const val MAX_TOAST_BODY = MAX_TOAST_LENGTH - TOAST_PREFIX.length

    /**
     * The install script sends stdout to stderr, so one stream holds everything in order, and prints
     * one of these markers as each step starts. A line then belongs to the step that printed it.
     */
    const val STEP_REPAIR = "@@step-repair@@"
    const val STEP_UPDATE = "@@step-update@@"
    const val STEP_INSTALL = "@@step-install@@"

    /** The pip-only script prints this and exits when fixing pip would upgrade or remove Python. */
    const val PYTHON_CHANGE_MARKER = "@@pip-would-change-python@@"

    /** The simulated plan line that means a Python package would change: python, python3.12, libpython3.12. */
    const val PYTHON_PLAN_PATTERN = "^(Inst|Remv|Purg) (lib)?python([0-9][^ ]*)? "

    /** apt's plan or install line for a package it has no download source for; it exits 0 anyway. */
    const val CANNOT_DOWNLOAD = "cannot be downloaded"

    /** apt's line when --no-upgrade and --reinstall meet: it exits 0 having done nothing. */
    const val UPGRADE_NOT_SET = "upgrade is not set"

    /** What the pip script prints (after "E: ") when python-pip was meant to be reinstalled and was not. */
    const val NOT_REINSTALLED = "python-pip was not reinstalled"

    // The IDE's own package source. A block about it is about the Python install; a block about any other
    // source (a dead mirror, a repository the student added) is not.
    private const val MAIN_SOURCE = "appdevforall"

    private val NO_NETWORK = listOf(
        "Could not resolve", "Temporary failure", "Unable to connect", "Network is unreachable",
        "connection timed out", "Connection failed",
        // Termux apt's own wording for a failed lookup, as seen with Wi-Fi off.
        "Something wicked happened resolving", "No address associated with hostname",
    )
    private val NOT_FOUND = listOf("Unable to locate package", "404  Not Found", "404 Not Found", "Hash Sum mismatch")
    private val LOCKED = listOf("Could not get lock", "Unable to acquire the dpkg frontend lock", "dpkg frontend lock", "is locked by another process")
    private val TLS = listOf("NOSPLIT", "Clearsigned file isn't valid", "certificate verif", "server certificate", "SSL certificate")
    private val NO_SPACE = listOf("No space left", "enough free space")
    private val UNKNOWN_PACKAGE = listOf("Unable to locate package", "has no installation candidate", "Couldn't find package")

    private val DPKG_PACKAGE = Regex("""dpkg: error processing (?:archive |package )?(\S+)""")

    private fun nonBlank(text: String) = text.lines().map { it.trimEnd() }.filter { it.isNotBlank() }

    /** The output of each step. Lines before any marker (an older script) count as the install step. */
    private fun steps(stderr: String): Map<String, List<String>> {
        val out = mutableMapOf<String, MutableList<String>>()
        var current = STEP_INSTALL
        for (line in nonBlank(stderr)) {
            val t = line.trim()
            if (t == STEP_REPAIR || t == STEP_UPDATE || t == STEP_INSTALL) current = t
            else out.getOrPut(current) { mutableListOf() }.add(line)
        }
        return out
    }

    /**
     * The error lines of a step, each with the indented lines under it: dpkg puts the reason (such as
     * "No space left on device") on a continuation line. Pass the lines untrimmed.
     */
    private fun hardLines(lines: List<String>): List<String> {
        val blocks = mutableListOf<String>()
        var inBlock = false
        for (line in lines) {
            val t = line.trim()
            if (line.first().isWhitespace()) {
                if (inBlock) blocks[blocks.lastIndex] = blocks.last() + " " + t
            } else {
                inBlock = t.startsWith("E:") || t.startsWith("dpkg: error")
                if (inBlock) blocks.add(t)
            }
        }
        return blocks
    }

    /**
     * What the update step says about the IDE's own source, as one message or null. apt prints a failed
     * source as a block: a line starting "Err:", "W:" or "E:" and the indented lines under it that give
     * the reason. Only blocks that name the IDE's source count. A sign-in need beats no network, which
     * beats "not on the server".
     */
    private fun updateReason(update: List<String>): String? {
        val blocks = mutableListOf<MutableList<String>>()
        for (line in update) {
            if (line.first().isWhitespace() && blocks.isNotEmpty()) blocks.last().add(line.trim())
            else blocks.add(mutableListOf(line.trim()))
        }
        val main = blocks.map { it.joinToString(" ") }.filter { b ->
            (b.startsWith("Err:") || b.startsWith("W:") || b.startsWith("E:")) && b.contains(MAIN_SOURCE)
        }
        fun any(needles: List<String>) = main.any { b -> needles.any { b.contains(it, ignoreCase = true) } }
        return when {
            any(TLS) -> Messages.SIGN_IN
            any(NO_NETWORK) -> Messages.NEEDS_INTERNET
            any(NOT_FOUND) -> Messages.NOT_ON_SERVER
            else -> null
        }
    }

    /**
     * The line that says what went wrong: from the install step, dpkg's "error processing package"
     * line first, since it names the package; then apt's last "E:" line other than the generic
     * "Sub-process ... returned an error code"; then that generic line. Then the same from the repair
     * step, the error field, the last stdout "E:" line, and the last line of output.
     */
    fun errorLine(error: String?, stderr: String, stdout: String): String? {
        val all = steps(stderr)
        fun pick(step: List<String>?): String? = step?.let { lines ->
            lines.map { it.trim() }.let { l ->
                l.lastOrNull { DPKG_PACKAGE.containsMatchIn(it) }
                    ?: l.lastOrNull { it.startsWith("E:") && !it.contains("Sub-process") }
                    ?: l.lastOrNull { it.startsWith("E:") }
            }
        }
        val outLines = nonBlank(stdout)
        return pick(all[STEP_INSTALL])
            ?: error?.lineSequence()?.lastOrNull { it.isNotBlank() }?.trim()
            ?: pick(all[STEP_REPAIR])
            ?: outLines.lastOrNull { it.startsWith("E:") }
            ?: all.values.flatten().lastOrNull { it.isNotBlank() }?.trim()
            ?: outLines.lastOrNull()
    }

    /** What a check command showed. [UNKNOWN] means it did not get an answer, so it proves nothing. */
    enum class Check { WORKS, FAILS, UNKNOWN }

    /**
     * Reads a check command's result. The IDE sets [error] when the command timed out or could not run, and
     * leaves it null when the command exited by itself. 137 and 143 are a kill from outside, for example by
     * Android when memory is low. Neither shows that Python is missing.
     */
    fun checkResult(exitCode: Int, error: String?): Check = when {
        error != null || exitCode < 0 || exitCode == 137 || exitCode == 143 -> Check.UNKNOWN
        exitCode == 0 -> Check.WORKS
        else -> Check.FAILS
    }

    /**
     * True when a failed run was caused by the missing interpreter, which waiting for the install fixes:
     * the shell said so, or it exited 127 while Python was missing and being installed.
     */
    fun isMissingInterpreter(exitCode: Int, stderr: String, stdout: String, pythonMissing: Boolean): Boolean {
        val output = stderr + "\n" + stdout
        return output.contains("python: not found") || output.contains("python: inaccessible or not found") ||
            (exitCode == 127 && pythonMissing)
    }

    /**
     * Whether a toast may be shown now. The Python-change advice shows once per IDE launch, and its
     * flag is spent only when a screen is there to show it, so an early call does not lose it.
     */
    fun mayShow(message: String, screenAvailable: Boolean, pipNoticeShown: java.util.concurrent.atomic.AtomicBoolean): Boolean {
        if (!screenAvailable) return false
        return message != Messages.PIP_WOULD_UPGRADE_PYTHON || pipNoticeShown.compareAndSet(false, true)
    }

    /** Shortens a detail line so the whole message still fits a toast. */
    fun shorten(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max - 1).trimEnd() + "…"

    /** Makes a failure line readable: dpkg's "error processing package X (--configure):" names the package. */
    private fun friendly(line: String): String {
        val pkg = DPKG_PACKAGE.find(line)?.groupValues?.get(1)
        return if (pkg != null) "dpkg could not set up $pkg" else line.removePrefix("E:").trim()
    }

    /** Which message these error lines mean, or null when none of the known causes matches. */
    private fun classify(lines: List<String>, error: String?): String? {
        val text = (listOfNotNull(error) + lines).joinToString("\n")
        fun has(needles: List<String>) = needles.any { text.contains(it, ignoreCase = true) }
        return when {
            error?.contains("timed out") == true -> Messages.INSTALL_TIMED_OUT
            has(NO_SPACE) -> Messages.NO_STORAGE
            has(LOCKED) -> Messages.APT_LOCKED
            has(TLS) -> Messages.SIGN_IN
            has(NO_NETWORK) -> Messages.NEEDS_INTERNET
            // apt reports a missing file as "404  Not Found"; a bare "not found" is the shell's missing command.
            has(NOT_FOUND) -> Messages.NOT_ON_SERVER
            // Any other fetch failure (503, connection reset) is the server or the connection, not "no network".
            has(listOf("Failed to fetch")) -> Messages.FETCH_FAILED
            else -> null
        }
    }

    /**
     * Which message to show for a failed install. Each step's output is kept apart (see STEP_*), and
     * warnings about an unrelated source, such as a dead third-party mirror, never decide it. In order:
     *  1. The install step failed only because the package is unknown, and the update step says why the
     *     IDE's own source could not be read (no network, or a Wi-Fi sign-in page): report that.
     *  2. The install step has error lines: classify them, else show the error line.
     *  3. The repair step has error lines: the same.
     *  4. The update step has a reason for the IDE's own source: report it.
     *  5. Otherwise the last line of output.
     * With no marked steps (an older script) all output counts as the install step. A host name that does
     * not contain "appdevforall" is not recognised as the IDE's source; offline then can read "not on the
     * server".
     */
    fun pythonInstallFailureMessage(label: String, error: String?, stderr: String, stdout: String, exitCode: Int): String {
        if (stderr.contains(PYTHON_CHANGE_MARKER)) return Messages.PIP_WOULD_UPGRADE_PYTHON
        if (error?.contains("timed out") == true) return Messages.INSTALL_TIMED_OUT
        val all = steps(stderr)
        val installHard = hardLines(all[STEP_INSTALL] ?: emptyList())
        val repairHard = hardLines(all[STEP_REPAIR] ?: emptyList())
        val update = all[STEP_UPDATE] ?: emptyList()
        val reason = updateReason(update)
        val message = when {
            (all[STEP_INSTALL] ?: emptyList()).any {
                it.contains(CANNOT_DOWNLOAD) || it.contains(UPGRADE_NOT_SET) || it.contains(NOT_REINSTALLED)
            } -> cannotDownloadMessage(update, reason)
            installHard.isNotEmpty() && installHard.all { l -> UNKNOWN_PACKAGE.any { l.contains(it) } } &&
                (reason == Messages.NEEDS_INTERNET || reason == Messages.SIGN_IN) -> reason
            installHard.isNotEmpty() -> classify(installHard, error)
            repairHard.isNotEmpty() -> classify(repairHard, error)
            else -> reason ?: classify(emptyList(), error)
        }
        return message ?: Messages.installFailed(
            label,
            friendly(errorLine(error, stderr, stdout) ?: "exit $exitCode"),
        )
    }

    /**
     * apt said a package "cannot be downloaded" (no source for it), or skipped or never made a reinstall. With a sign-in or no-network reason
     * from the IDE's source, or any fetch/resolve failure in the update step, it is the network. With no
     * such evidence it is not a "restart" problem; "isn't on the package server" is the closest message.
     */
    private fun cannotDownloadMessage(update: List<String>, reason: String?): String = when {
        reason == Messages.NEEDS_INTERNET || reason == Messages.SIGN_IN -> reason
        update.any { l -> (NO_NETWORK + "Failed to fetch").any { l.contains(it, ignoreCase = true) } } -> Messages.NEEDS_INTERNET
        else -> Messages.NOT_ON_SERVER
    }

    /** Every message the install path shows, in one place so a test can check the lengths. */
    object Messages {
        const val DOWNLOADING = "Downloading Python once. Needs internet, 750 MB free."
        const val PIP_MISSING = "Python is here but pip is missing. Installing pip…"
        const val WAITING_FOR_APT = "Waiting for another install to finish…"
        const val STILL_INSTALLING = "Python is still installing. Try again when it's done."
        const val INSTALLED_PYTHON = "Installed Python."
        const val PIP_NOT_WORKING = "Pip failed. Restart, or turn Python Tools off and on."
        const val PYTHON_NOT_WORKING = "Python installed but won't start. Restart to try again."
        const val PYTHON_CHECK_FAILED = "Could not check Python. Restart to try again."
        const val PIP_WOULD_UPGRADE_PYTHON = "Pip is broken. Update Python in the Terminal to fix it."
        const val INSTALL_TIMED_OUT = "Install timed out. Check internet, then restart."
        const val NO_STORAGE = "Not enough storage. Free 750 MB, then restart."
        const val APT_LOCKED = "Another install is running. Restart when it ends."
        const val SIGN_IN = "The Wi-Fi may need a sign-in. Sign in, then restart."
        const val NEEDS_INTERNET = "Python needs internet once. Connect, then restart."
        const val NOT_ON_SERVER = "Python isn't on the package server now. Try later."
        const val FETCH_FAILED = "The package server failed to answer. Try later."
        const val BUNDLED_UNPACK_FAILED = "Could not unpack the bundled Python packages."
        const val BUNDLED_INSTALLING = "Installing language server, Flask, gunicorn. Runs once."

        fun couldNotStart(label: String) = "Could not start the $label install."
        fun didNotFinish(label: String) = "The $label install stopped before it finished."
        fun installed(label: String) = "Installed $label."
        fun installFailed(label: String, detail: String): String {
            val prefix = "Failed to install $label: "
            return prefix + shorten(detail.removePrefix("E:").trim(), MAX_TOAST_BODY - prefix.length)
        }
    }
}
