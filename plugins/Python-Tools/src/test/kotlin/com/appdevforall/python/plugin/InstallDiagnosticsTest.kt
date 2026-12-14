package com.appdevforall.python.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.appdevforall.python.plugin.InstallDiagnostics as D

class InstallDiagnosticsTest {

    private fun failure(stderr: String = "", stdout: String = "", error: String? = null) =
        D.pythonInstallFailureMessage("Python", error, stderr, stdout, 100)

    // Item 11/38: the real error line, not apt's progress.
    @Test fun errorLinePrefersStderrELine() {
        val line = D.errorLine(null, "W: noise\nE: Unable to correct problems\n", "Setting up python (3.12)\nProgress: [ 90%]")
        assertEquals("E: Unable to correct problems", line)
    }

    @Test fun errorLineFallsBackToStdoutELineThenStderrThenStdout() {
        assertEquals("E: from stdout", D.errorLine(null, "", "Reading...\nE: from stdout\nDone"))
        assertEquals("some stderr", D.errorLine(null, "first\nsome stderr\n", "progress"))
        assertEquals("progress", D.errorLine(null, "", "progress\n"))
        assertEquals(null, D.errorLine(null, "", ""))
    }

    @Test fun unknownFailureShowsEStderrLineNotProgress() {
        val msg = failure(stderr = "E: Sub-process /usr/bin/dpkg returned an error code (1)", stdout = "Progress: [ 80%]")
        assertTrue(msg, msg.contains("Sub-process /usr/bin/dpkg"))
        assertFalse(msg, msg.contains("Progress"))
    }

    @Test fun dpkgRepairErrorOnStderrIsReported() {
        val msg = failure(stderr = "dpkg: error processing package foo (--configure):\n installed foo package post-installation script subprocess returned error exit status 1")
        assertTrue(msg, msg.contains("foo"))
    }

    // Fix 4: the package-naming dpkg line beats the generic Sub-process line.
    @Test fun dpkgErrorLineBeatsSubProcessLine() {
        val stderr = "dpkg: error processing package python (--configure):\n" +
            " script returned error exit status 1\n" +
            "E: Sub-process /usr/bin/dpkg returned an error code (1)"
        assertEquals("dpkg: error processing package python (--configure):", D.errorLine(null, stderr, ""))
        assertEquals("Failed to install Python: dpkg could not set up python", failure(stderr = stderr))
    }

    // Fix 4: an E: line left by the -f install repair step is not the install's failure.
    @Test fun staleRepairErrorIsNotReported() {
        val stderr = "E: Packages need to be removed but remove is disabled.\n${D.STEP_MARKER}\n" +
            "E: Failed to fetch https://packages.appdevforall.org/p/python.deb 503  Service Unavailable"
        assertEquals(D.Messages.FETCH_FAILED, failure(stderr = stderr))
        assertEquals("E: Failed to fetch https://packages.appdevforall.org/p/python.deb 503  Service Unavailable",
            D.errorLine(null, stderr, ""))
    }

    @Test fun repairErrorIsReportedWhenInstallStepSaysNothing() {
        val stderr = "dpkg: error processing package foo (--configure):\n${D.STEP_MARKER}\n"
        assertEquals("Failed to install Python: dpkg could not set up foo", failure(stderr = stderr))
    }

    // Fix 1: warnings about an unrelated source are normal output and must not decide the message.
    private val deadMirror = "W: Failed to fetch http://dead.example.org/dists/x/InRelease  Could not resolve 'dead.example.org'\n" +
        "W: Some index files failed to download. They have been ignored, or old ones used instead."

    @Test fun deadMirrorWithRealDpkgErrorReportsDpkg() {
        val msg = failure(stderr = deadMirror + "\n${D.STEP_MARKER}\n" +
            "dpkg: error processing package python (--configure):\nE: Sub-process /usr/bin/dpkg returned an error code (1)")
        assertEquals("Failed to install Python: dpkg could not set up python", msg)
    }

    @Test fun deadMirrorWithRealServer503ReportsFetchFailed() {
        val msg = failure(stderr = deadMirror + "\n${D.STEP_MARKER}\n" +
            "E: Failed to fetch https://packages.appdevforall.org/p/python.deb 503  Service Unavailable")
        assertEquals(D.Messages.FETCH_FAILED, msg)
    }

    @Test fun deadMirror404WithRealDpkgErrorIsNotNotOnServer() {
        val msg = failure(
            stderr = "W: Failed to fetch http://dead.example.org/x 404  Not Found\n${D.STEP_MARKER}\n" +
                "dpkg: error processing package python (--configure):",
            stdout = "Err:3 http://dead.example.org/ x InRelease\n  404  Not Found",
        )
        assertEquals("Failed to install Python: dpkg could not set up python", msg)
    }

    @Test fun offlineWithOnlyWarningsStillSaysNeedsInternet() {
        val msg = failure(stderr = "W: Failed to fetch https://packages.appdevforall.org/dists/x/InRelease  " +
            "Temporary failure resolving 'packages.appdevforall.org'\nW: Some index files failed to download.")
        assertEquals(D.Messages.NEEDS_INTERNET, msg)
    }

    @Test fun offlineWithStaleListsSaysNeedsInternet() {
        val msg = failure(
            stderr = "W: Failed to fetch https://packages.appdevforall.org/dists/x/InRelease  Could not resolve " +
                "'packages.appdevforall.org'\n${D.STEP_MARKER}\nE: Unable to locate package python",
        )
        assertEquals(D.Messages.NEEDS_INTERNET, msg)
    }

    @Test fun missingPackageWithNoNetworkWarningIsNotOnServer() {
        assertEquals(D.Messages.NOT_ON_SERVER, failure(stderr = "${D.STEP_MARKER}\nE: Unable to locate package python"))
    }

    @Test fun pipWouldChangePython() {
        assertEquals(D.Messages.PIP_WOULD_UPGRADE_PYTHON, failure(stderr = D.PYTHON_CHANGE_MARKER))
    }

    // Item 33: only a real network failure says "needs internet".
    @Test fun noNetworkSaysNeedsInternet() {
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = "E: Failed to fetch http://x/y Temporary failure resolving 'x'"))
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = "W: Could not resolve 'packages.appdevforall.org'"))
    }

    @Test fun otherFetchFailuresDoNotSayNeedsInternet() {
        assertEquals(D.Messages.FETCH_FAILED, failure(stderr = "E: Failed to fetch http://x/y 503  Service Unavailable"))
        assertEquals(D.Messages.FETCH_FAILED, failure(stderr = "E: Failed to fetch http://x/y Connection reset by peer"))
    }

    @Test fun notFoundIsNotOnServer() {
        assertEquals(D.Messages.NOT_ON_SERVER, failure(stderr = "E: Failed to fetch http://x/y 404  Not Found"))
        assertEquals(D.Messages.NOT_ON_SERVER, failure(stderr = "E: Unable to locate package python"))
    }

    @Test fun storageAndLockAndTimeout() {
        assertEquals(D.Messages.NO_STORAGE, failure(stderr = "E: You don't have enough free space in /data"))
        assertEquals(D.Messages.APT_LOCKED, failure(stderr = "E: Could not get lock /var/lib/dpkg/lock"))
        assertEquals(D.Messages.INSTALL_TIMED_OUT, failure(error = "Command timed out after 3600000 ms"))
    }

    // Item 25/31
    @Test fun missingInterpreterNeedsTheTextOr127WithPythonMissing() {
        assertTrue(D.isMissingInterpreter(1, "sh: python: not found", "", pythonMissing = true))
        assertTrue(D.isMissingInterpreter(127, "", "", pythonMissing = true))
        assertFalse(D.isMissingInterpreter(127, "", "", pythonMissing = false))
        assertFalse(D.isMissingInterpreter(127, "sh: ./helper: not found", "", pythonMissing = false))
        assertFalse(D.isMissingInterpreter(1, "", "No Python entry point found (looked for app.py)", pythonMissing = true))
        assertFalse(D.isMissingInterpreter(1, "Traceback ... NameError", "", pythonMissing = true))
    }

    // Item 14: every message fits two toast lines.
    @Test fun messagesFitAToast() {
        val all = listOf(
            D.Messages.DOWNLOADING, D.Messages.PIP_MISSING, D.Messages.WAITING_FOR_APT,
            D.Messages.STILL_INSTALLING, D.Messages.INSTALLED_PYTHON, D.Messages.PIP_NOT_WORKING,
            D.Messages.PIP_WOULD_UPGRADE_PYTHON, D.Messages.INSTALL_TIMED_OUT, D.Messages.NO_STORAGE, D.Messages.APT_LOCKED, D.Messages.SIGN_IN,
            D.Messages.NEEDS_INTERNET, D.Messages.NOT_ON_SERVER, D.Messages.FETCH_FAILED,
            D.Messages.BUNDLED_UNPACK_FAILED, D.Messages.BUNDLED_INSTALLING,
            D.Messages.couldNotStart("Python"), D.Messages.didNotFinish("Python packages"),
            D.Messages.installed("Python packages"),
            D.Messages.installFailed("Python packages", "E: " + "x".repeat(300)),
            failure(stderr = "E: " + "y".repeat(300)),
        )
        // The whole toast, with the prefix notify adds.
        all.forEach { assertTrue("${it.length}: $it", (D.TOAST_PREFIX + it).length <= D.MAX_TOAST_LENGTH) }
    }

    // Item 13/27
    @Test fun didNotFinishDoesNotSayCouldNotStart() {
        assertFalse(D.Messages.didNotFinish("Python").contains("Could not start"))
    }
}
