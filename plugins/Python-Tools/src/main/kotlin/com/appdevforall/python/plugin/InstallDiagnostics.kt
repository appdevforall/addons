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
     * The install script prints this on stderr once the repair steps are done and the install begins.
     * Output before it comes from the repair steps, whose failures are expected and only matter when
     * the install step itself says nothing.
     */
    const val STEP_MARKER = "@@install-step@@"

    /** The pip-only script prints this and exits when fixing pip would upgrade or remove Python. */
    const val PYTHON_CHANGE_MARKER = "@@pip-would-change-python@@"

    // The IDE's own package source. A line about it is about the Python install; a line about any other
    // source (a dead mirror, a repository the student added) is not.
    private const val MAIN_SOURCE = "appdevforall"

    private val NO_NETWORK = listOf("Could not resolve", "Temporary failure", "Unable to connect", "Network is unreachable")
    private val NOT_FOUND = listOf("Unable to locate package", "404  Not Found", "404 Not Found", "Hash Sum mismatch")
    private val LOCKED = listOf("Could not get lock", "Unable to acquire the dpkg frontend lock", "dpkg frontend lock", "is locked by another process")
    private val TLS = listOf("NOSPLIT", "Clearsigned file isn't valid", "certificate verif", "server certificate", "SSL certificate")
    private val NO_SPACE = listOf("No space left", "enough free space")

    private val DPKG_PACKAGE = Regex("""dpkg: error processing (?:archive |package )?(\S+)""")

    private fun nonBlank(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

    /** The stderr of the failing step: what follows the last marker, or all of it when no marker is there. */
    private fun failingStep(stderr: String): List<String> {
        val at = stderr.lastIndexOf(STEP_MARKER)
        return nonBlank(if (at < 0) stderr else stderr.substring(at + STEP_MARKER.length))
    }

    private fun beforeMarker(stderr: String): List<String> {
        val at = stderr.lastIndexOf(STEP_MARKER)
        return if (at < 0) emptyList() else nonBlank(stderr.substring(0, at))
    }

    private fun hardLines(lines: List<String>) =
        lines.filter { it.startsWith("E:") || it.startsWith("dpkg: error") }

    /**
     * The line that says what went wrong, taken from the failing step: dpkg's "error processing package"
     * line first, since it names the package; then apt's last "E:" line other than the generic
     * "Sub-process ... returned an error code"; then that generic line. Then the last stdout "E:" line,
     * the error field, the repair steps' output, the last stderr line and the last stdout line.
     */
    fun errorLine(error: String?, stderr: String, stdout: String): String? {
        val step = failingStep(stderr)
        val outLines = nonBlank(stdout)
        return step.lastOrNull { DPKG_PACKAGE.containsMatchIn(it) }
            ?: step.lastOrNull { it.startsWith("E:") && !it.contains("Sub-process") }
            ?: step.lastOrNull { it.startsWith("E:") }
            ?: outLines.lastOrNull { it.startsWith("E:") }
            ?: error?.lineSequence()?.lastOrNull { it.isNotBlank() }?.trim()
            ?: hardLines(beforeMarker(stderr)).lastOrNull()
            ?: step.lastOrNull()
            ?: outLines.lastOrNull()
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

    /** Shortens a detail line so the whole message still fits a toast. */
    fun shorten(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max - 1).trimEnd() + "…"

    /** Makes a failure line readable: dpkg's "error processing package X (--configure):" names the package. */
    private fun friendly(line: String): String {
        val pkg = DPKG_PACKAGE.find(line)?.groupValues?.get(1)
        return if (pkg != null) "dpkg could not set up $pkg" else line.removePrefix("E:").trim()
    }

    private fun classify(lines: List<String>, error: String?): String? {
        val text = (listOfNotNull(error) + lines).joinToString("\n")
        fun has(needles: List<String>) = needles.any { text.contains(it, ignoreCase = true) }
        return when {
            error?.contains("timed out") == true -> Messages.INSTALL_TIMED_OUT
            has(NO_SPACE) -> Messages.NO_STORAGE
            has(LOCKED) -> Messages.APT_LOCKED
            has(TLS) -> Messages.SIGN_IN
            // No network at all. Checked before "not available": with no network, update only warns,
            // and the install then reports the package as missing.
            has(NO_NETWORK) -> Messages.NEEDS_INTERNET
            // apt reports a missing file as "404  Not Found"; a bare "not found" is the shell's missing command.
            has(NOT_FOUND) -> Messages.NOT_ON_SERVER
            // Any other fetch failure (503, connection reset) is the server or the connection, not "no network".
            has(listOf("Failed to fetch")) -> Messages.FETCH_FAILED
            else -> null
        }
    }

    /**
     * Which message to show for a failed install.
     *
     * Without Error-Mode=any, "W:" and "Err:" lines about an unrelated source, such as a dead third-party
     * mirror, are normal output, so they must not decide the message. The decision uses, in order: the
     * failing step's "E:" and dpkg lines and "Err:" lines about the IDE's own source; then, when the
     * install step reported none, the repair steps' errors; then, with no error line at all, the "W:" lines.
     * When the install step reports only that the package is missing and the IDE's own source warned
     * about the network, the cause is the network. Offline with stale package lists is covered by that rule;
     * it still reads "not on the server" when the warning does not name the IDE's own source.
     */
    fun pythonInstallFailureMessage(label: String, error: String?, stderr: String, stdout: String, exitCode: Int): String {
        if (stderr.contains(PYTHON_CHANGE_MARKER)) return Messages.PIP_WOULD_UPGRADE_PYTHON
        val step = failingStep(stderr)
        val allLines = nonBlank(stderr) + nonBlank(stdout)
        val mainErr = nonBlank(stdout).filter { it.startsWith("Err:") && it.contains(MAIN_SOURCE) }
        val stepHard = hardLines(step) + mainErr
        val mainNetwork = allLines.any { line ->
            line.contains(MAIN_SOURCE) && NO_NETWORK.any { line.contains(it, ignoreCase = true) }
        }
        val message = if (stepHard.isNotEmpty()) {
            val onlyMissing = stepHard.all { l -> NOT_FOUND.any { l.contains(it, ignoreCase = true) } } &&
                stepHard.any { it.contains("Unable to locate package") }
            if (onlyMissing && mainNetwork) Messages.NEEDS_INTERNET else classify(stepHard, error)
        } else {
            val earlier = hardLines(beforeMarker(stderr))
            val warnings = allLines.filter { it.startsWith("W:") || it.startsWith("Err:") }
            when {
                error?.contains("timed out") == true -> Messages.INSTALL_TIMED_OUT
                earlier.isNotEmpty() -> classify(earlier, error)
                else -> classify(warnings, error)
            }
        }
        return message ?: Messages.installFailed(
            label,
            friendly(errorLine(error, stderr, stdout) ?: "exit $exitCode"),
        )
    }

    /** Every message the install path shows, in one place so a test can check the lengths. */
    object Messages {
        const val DOWNLOADING = "Downloading Python once. Needs internet, 750 MB free."
        const val PIP_MISSING = "Python is here but pip is missing. Installing pip…"
        const val WAITING_FOR_APT = "Waiting for another install to finish…"
        const val STILL_INSTALLING = "Python is still installing. Try again when it's done."
        const val INSTALLED_PYTHON = "Installed Python."
        const val PIP_NOT_WORKING = "Pip failed. Restart, or turn Python Tools off and on."
        const val PIP_WOULD_UPGRADE_PYTHON = "Fixing pip would upgrade Python, so it was skipped."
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
