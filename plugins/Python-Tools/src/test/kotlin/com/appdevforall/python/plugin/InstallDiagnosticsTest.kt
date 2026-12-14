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
        assertTrue(msg, msg.contains("Sub-process /usr/bin/dpkg returned an error code"))
        assertFalse(msg, msg.contains("Progress"))
    }

    @Test fun dpkgRepairErrorOnStderrIsReported() {
        val msg = failure(stderr = "dpkg: error processing package foo (--configure):\n installed foo package post-installation script subprocess returned error exit status 1")
        assertTrue(msg, msg.contains("dpkg: error processing package foo"))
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
    @Test fun missingInterpreterIsExit127OrNotFound() {
        assertTrue(D.isMissingInterpreter(127, "", ""))
        assertTrue(D.isMissingInterpreter(1, "sh: python: not found", ""))
        assertFalse(D.isMissingInterpreter(1, "", "No Python entry point found (looked for app.py)"))
        assertFalse(D.isMissingInterpreter(1, "Traceback ... NameError", ""))
    }

    // Item 14: every message fits two toast lines.
    @Test fun messagesFitAToast() {
        val all = listOf(
            D.Messages.DOWNLOADING, D.Messages.PIP_MISSING, D.Messages.WAITING_FOR_APT,
            D.Messages.STILL_INSTALLING, D.Messages.INSTALLED_PYTHON, D.Messages.PIP_NOT_WORKING,
            D.Messages.INSTALL_TIMED_OUT, D.Messages.NO_STORAGE, D.Messages.APT_LOCKED, D.Messages.SIGN_IN,
            D.Messages.NEEDS_INTERNET, D.Messages.NOT_ON_SERVER, D.Messages.FETCH_FAILED,
            D.Messages.BUNDLED_UNPACK_FAILED, D.Messages.BUNDLED_INSTALLING,
            D.Messages.couldNotStart("Python"), D.Messages.didNotFinish("Python packages"),
            D.Messages.installed("Python packages"),
            D.Messages.installFailed("Python packages", "E: " + "x".repeat(300)),
            failure(stderr = "E: " + "y".repeat(300)),
        )
        all.forEach { assertTrue("${it.length}: $it", it.length <= D.MAX_TOAST_BODY) }
    }

    // Item 13/27
    @Test fun didNotFinishDoesNotSayCouldNotStart() {
        assertFalse(D.Messages.didNotFinish("Python").contains("Could not start"))
    }
}
