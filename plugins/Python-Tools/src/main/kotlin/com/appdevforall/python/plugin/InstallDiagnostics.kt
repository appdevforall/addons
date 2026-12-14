package com.appdevforall.python.plugin

/**
 * Turns the output of the apt install script into a message for the student. Pure string logic with
 * no Android or plugin-API types, so it can be unit-tested on the JVM.
 */
internal object InstallDiagnostics {

    /** Longest message body that fits a text toast: Android 12 and later cut toasts to two lines. */
    const val MAX_TOAST_BODY = 72

    private val APT_ERROR_PREFIXES = listOf("E:", "W:", "Err:", "dpkg: error")

    /**
     * The line that says what went wrong: apt's last "E:" line, preferring stderr, where apt writes
     * errors, over stdout, which holds progress lines. Falls back to the last non-blank stderr line,
     * then to the last non-blank stdout line, then to null.
     */
    fun errorLine(error: String?, stderr: String, stdout: String): String? {
        val errLines = stderr.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val outLines = stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return errLines.lastOrNull { it.startsWith("E:") }
            ?: outLines.lastOrNull { it.startsWith("E:") }
            ?: errLines.lastOrNull { it.startsWith("dpkg: error") }
            ?: error?.lineSequence()?.lastOrNull { it.isNotBlank() }?.trim()
            ?: errLines.lastOrNull()
            ?: outLines.lastOrNull()
    }

    /** True when a failed run was caused by the missing interpreter, which waiting for the install fixes. */
    fun isMissingInterpreter(exitCode: Int, stderr: String, stdout: String): Boolean {
        if (exitCode == 127) return true
        val output = stderr + "\n" + stdout
        return output.contains("python: not found") || output.contains("python: inaccessible or not found")
    }

    /** Shortens a detail line so the whole message still fits a toast. */
    fun shorten(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max - 1).trimEnd() + "…"

    fun pythonInstallFailureMessage(label: String, error: String?, stderr: String, stdout: String, exitCode: Int): String {
        // Match only apt and dpkg error lines from stdout: it also names packages such as ca-certificates.
        val errors = listOfNotNull(
            error,
            stderr,
            stdout.lineSequence().filter { line ->
                val l = line.trimStart()
                APT_ERROR_PREFIXES.any { l.startsWith(it) }
            }.joinToString("\n"),
        ).joinToString("\n")
        val text = listOfNotNull(error, stderr, stdout).joinToString("\n")
        fun has(vararg needles: String) = needles.any { errors.contains(it, ignoreCase = true) }
        return when {
            error?.contains("timed out") == true -> Messages.INSTALL_TIMED_OUT
            has("No space left", "enough free space") || text.contains("No space left on device") ->
                Messages.NO_STORAGE
            has("Could not get lock", "Unable to acquire the dpkg frontend lock", "dpkg frontend lock", "is locked by another process") ->
                Messages.APT_LOCKED
            has("NOSPLIT", "Clearsigned file isn't valid",
                "certificate verif", "server certificate", "SSL certificate") ->
                Messages.SIGN_IN
            // No network at all. Checked before "not available": with no network, update only warns,
            // and the install then reports the package as missing.
            has("Could not resolve", "Temporary failure", "Unable to connect", "Network is unreachable") ->
                Messages.NEEDS_INTERNET
            // apt reports a missing file as "404  Not Found"; a bare "not found" is the shell's missing command.
            has("Unable to locate package", "404  Not Found", "404 Not Found", "Hash Sum mismatch") ->
                Messages.NOT_ON_SERVER
            // Any other fetch failure (503, connection reset) is the server or the connection, not "no network".
            has("Failed to fetch") -> Messages.FETCH_FAILED
            else -> Messages.installFailed(
                label,
                errorLine(error, stderr, stdout) ?: "exit $exitCode",
            )
        }
    }

    /** Every message the install path shows, in one place so a test can check the lengths. */
    object Messages {
        const val DOWNLOADING = "Downloading Python once. Needs internet and 750 MB free."
        const val PIP_MISSING = "Python is here but pip is missing. Installing pip…"
        const val WAITING_FOR_APT = "Waiting for another install to finish…"
        const val STILL_INSTALLING = "Python is still installing. Try again when it's done."
        const val INSTALLED_PYTHON = "Installed Python."
        const val PIP_NOT_WORKING = "Python installed, but pip isn't working. Restart Code on the Go."
        const val INSTALL_TIMED_OUT = "Python install timed out. Check internet, then restart Code on the Go."
        const val NO_STORAGE = "Not enough storage for Python. Free 750 MB, then restart Code on the Go."
        const val APT_LOCKED = "Another install is running. Restart Code on the Go when it ends."
        const val SIGN_IN = "The Wi-Fi may need a sign-in. Sign in, then restart Code on the Go."
        const val NEEDS_INTERNET = "Python needs internet once. Connect, then restart Code on the Go."
        const val NOT_ON_SERVER = "Python isn't on the package server now. Try again later."
        const val FETCH_FAILED = "The package server failed to send Python. Try again later."
        const val BUNDLED_UNPACK_FAILED = "Could not unpack the bundled Python packages."
        const val BUNDLED_INSTALLING = "Installing Python language server, Flask, gunicorn. Runs once."

        fun couldNotStart(label: String) = "Could not start the $label install."
        fun didNotFinish(label: String) = "The $label install stopped before it finished."
        fun installed(label: String) = "Installed $label."
        fun installFailed(label: String, detail: String): String {
            val prefix = "Failed to install $label: "
            return prefix + shorten(detail.removePrefix("E:").trim(), MAX_TOAST_BODY - prefix.length)
        }
    }
}
