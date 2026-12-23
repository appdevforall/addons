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

    private val R = D.STEP_REPAIR
    private val U = D.STEP_UPDATE
    private val I = D.STEP_INSTALL

    // Realistic apt output. The script sends stdout to stderr, so every line is on stderr, each step
    // after its marker; an "Err:" block is the Err line plus indented lines giving the reason.
    private val mainOffline =
        "Err:1 https://packages.appdevforall.org stable InRelease\n" +
            "  Could not resolve 'packages.appdevforall.org'\n" +
            "Reading package lists...\n" +
            "W: Failed to fetch https://packages.appdevforall.org/dists/stable/InRelease  Could not resolve 'packages.appdevforall.org'\n" +
            "W: Some index files failed to download. They have been ignored, or old ones used instead."
    private val mainCaptive =
        "Ign:1 https://packages.appdevforall.org stable InRelease\n" +
            "Err:2 https://packages.appdevforall.org stable InRelease\n" +
            "  Clearsigned file isn't valid, got 'NOSPLIT' (does the network require authentication?)\n" +
            "W: Failed to fetch https://packages.appdevforall.org/dists/stable/InRelease  Clearsigned file isn't valid, got 'NOSPLIT' (does the network require authentication?)\n" +
            "W: Some index files failed to download. They have been ignored, or old ones used instead."
    private val deadMirror =
        "Err:3 http://dead.example.org/ubuntu stable InRelease\n" +
            "  Could not resolve 'dead.example.org'\n" +
            "W: Failed to fetch http://dead.example.org/ubuntu/dists/stable/InRelease  Could not resolve 'dead.example.org'\n" +
            "W: Some index files failed to download. They have been ignored, or old ones used instead."
    private val unknownPackage = "Reading package lists...\nE: Unable to locate package python\nE: Unable to locate package python-pip"
    private val dpkgFailure = "dpkg: error processing package python (--configure):\n" +
        " installed python package post-installation script subprocess returned error exit status 1\n" +
        "E: Sub-process /usr/bin/dpkg returned an error code (1)"

    // Python script order: repair (dpkg configure, plain repair), update, install.
    private fun steps(repair: String = "", update: String = "", install: String = "") =
        "$R\n$repair\n$U\n$update\n$I\n$install\n"

    // Pip script order: update, then the guarded repair, then install.
    private fun pipSteps(update: String = "", repair: String = "", install: String = "") =
        "$U\n$update\n$R\n$repair\n$I\n$install\n"

    @Test fun offlineFirstInstallWithEmptyListsSaysNeedsInternet() {
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = steps(update = mainOffline, install = unknownPackage)))
    }

    @Test fun offlineWithStaleListsSaysNeedsInternet() {
        val install = "E: Failed to fetch https://packages.appdevforall.org/pool/python.deb  Could not resolve 'packages.appdevforall.org'\n" +
            "E: Unable to fetch some archives, maybe run apt-get update or try with --fix-missing?"
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = steps(update = mainOffline, install = install)))
    }

    private val offlineUpdate =
        "Err:1 https://mirror.example.net stable InRelease\n" +
            "  Temporary failure resolving 'mirror.example.net'\n" +
            "W: Failed to fetch https://mirror.example.net/dists/stable/InRelease  Temporary failure resolving 'mirror.example.net'\n" +
            "W: Some index files failed to download. They have been ignored, or old ones used instead."
    private val cannotDownload = "Reinstallation of python-pip is not possible, it cannot be downloaded."

    @Test fun pipCannotBeDownloadedAfterFailedUpdateSaysNeedsInternet() {
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = steps(update = offlineUpdate, install = cannotDownload)))
    }

    @Test fun pipCannotBeDownloadedWithOtherSourceFetchFailureSaysNeedsInternet() {
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = steps(update = deadMirror, install = cannotDownload)))
    }

    @Test fun pipCannotBeDownloadedWithNoNetworkEvidenceIsNotARestartMessage() {
        assertEquals(D.Messages.NOT_ON_SERVER, failure(stderr = steps(update = "Reading package lists...", install = cannotDownload)))
    }

    @Test fun pipScriptFailsWhenAptSaysCannotBeDownloaded() {
        val script = InstallScripts.PIP_INSTALL_SCRIPT
        val check = "grep '${D.CANNOT_DOWNLOAD}' >&2; then exit 1; fi"
        val install = script.substringAfter(D.STEP_INSTALL)
        assertEquals(2, Regex(Regex.escape(check)).findAll(install).count())
        assertTrue(script.contains("exec </dev/null 1>&2"))
        assertTrue(script.contains(D.PYTHON_CHANGE_MARKER))
    }

    @Test fun pipPlanAndRealInstallUseTheSamePackageFlags() {
        val script = InstallScripts.PIP_INSTALL_SCRIPT
        val plan = script.lines().first { it.startsWith("plan=") }
        val real = script.lines().first { it.startsWith("out=") && it.contains("install python-pip") }
        fun args(line: String) = line.substringAfter("apt-get ").substringBefore(" 2>&1").split(" ")
        val planArgs = args(plan).filter { it != "-s" }
        val realArgs = args(real).filter { it !in D_OPTS }
        assertEquals(planArgs, realArgs)
        assertFalse(real.contains("--no-upgrade"))
        assertTrue(real.contains("\$pipflag") && plan.contains("\$pipflag"))
        assertFalse(InstallScripts.PYTHON_INSTALL_SCRIPT.contains("--no-upgrade"))
        assertTrue(script.contains("echo 'E: ${D.NOT_REINSTALLED}' >&2; exit 1"))
    }

    @Test fun pipRepairIsSimulatedAndGuardedBeforeTheRealRepair() {
        val script = InstallScripts.PIP_INSTALL_SCRIPT
        val sim = script.indexOf("apt-get -s ${InstallScripts.REPAIR_FLAGS}")
        val guard = script.indexOf("grep -qE '${D.PYTHON_PLAN_PATTERN}'")
        val marker = script.indexOf("echo '${D.PYTHON_CHANGE_MARKER}'; exit 3")
        val real = script.indexOf("\napt-get ${InstallScripts.REPAIR_FLAGS} || true")
        val update = script.indexOf(D.STEP_UPDATE + "'")
        val updateCmd = script.indexOf("apt-get ${InstallScripts.APT_OPTS} update\n")
        val repairTag = script.lastIndexOf(D.STEP_REPAIR + "'")
        val install = script.indexOf(D.STEP_INSTALL + "'")
        val dpkg = script.indexOf("dpkg --force-confdef --force-confold --configure -a")
        // dpkg configure, then update (fresh lists), then the guarded repair, then the pip install.
        assertTrue(dpkg in 0 until update)
        assertTrue(update < updateCmd)
        assertTrue(updateCmd < repairTag)
        assertTrue(repairTag < sim)
        assertTrue(sim < guard)
        assertTrue(guard < marker)
        assertTrue(marker < real)
        assertTrue(real < install)
        // The pip path's only -f install is the guarded one.
        assertEquals(script.indexOf("apt-get ${InstallScripts.REPAIR_FLAGS}"), script.lastIndexOf("apt-get ${InstallScripts.REPAIR_FLAGS}"))
        assertTrue(script.contains("export LC_ALL=C"))
    }

    @Test fun pythonInstallScriptKeepsItsPlainRepair() {
        val script = InstallScripts.PYTHON_INSTALL_SCRIPT
        assertTrue(script.contains("\napt-get ${InstallScripts.REPAIR_FLAGS} || true\n"))
        // Only the part for a working Python simulates and refuses; a missing or damaged one is just installed.
        assertTrue(script.startsWith(InstallScripts.INSTALL_SCRIPT_PREAMBLE + InstallScripts.STOP_IF_PYTHON_WORKS))
        val install = script.removePrefix(InstallScripts.INSTALL_SCRIPT_PREAMBLE + InstallScripts.STOP_IF_PYTHON_WORKS)
        assertFalse(install.contains("apt-get -s"))
        assertFalse(install.contains(D.PYTHON_CHANGE_MARKER))
    }

    @Test fun pythonChangeMarkerIsThePythonChangeMessageWhateverStepTagCameLast() {
        val stderr = "${D.STEP_REPAIR}\nInst python3.12 (3.12.4 stable)\n${D.PYTHON_CHANGE_MARKER}\n"
        assertEquals(D.Messages.PIP_WOULD_UPGRADE_PYTHON, D.pythonInstallFailureMessage("pip", null, stderr, "", 3))
    }

    @Test fun pipScriptStepOrderAttributesEachFailureToItsOwnStep() {
        // An update failure with nothing after it: the update step's reason.
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = pipSteps(update = mainOffline)))
        // A repair failure after an offline update is the repair's, not the update's.
        assertEquals("Failed to install Python: dpkg could not set up python",
            failure(stderr = pipSteps(update = mainOffline, repair = dpkgFailure)))
        // The guard refuses: the marker follows the repair tag, and wins over an earlier update warning.
        val refusal = pipSteps(update = mainOffline, repair = "Inst python3.12 (3.12.4 stable)\n${D.PYTHON_CHANGE_MARKER}")
        assertEquals(D.Messages.PIP_WOULD_UPGRADE_PYTHON, D.pythonInstallFailureMessage("pip", null, refusal, "", 3))
        // An install failure after a clean update and repair is the install's.
        assertEquals("Failed to install Python: dpkg could not set up python",
            failure(stderr = pipSteps(update = "Reading package lists...", repair = "0 upgraded, 0 newly installed", install = dpkgFailure)))
        // Offline update then an unknown package in the install step reads as no internet.
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = pipSteps(update = mainOffline, install = unknownPackage)))
    }

    @Test fun pythonInstallScriptRunsDpkgConfigureRepairUpdateThenInstall() {
        val script = InstallScripts.PYTHON_INSTALL_SCRIPT
        val repairTag = script.indexOf("echo '${D.STEP_REPAIR}'")
        val dpkg = script.indexOf("dpkg --force-confdef --force-confold --configure -a")
        val repair = script.indexOf("\napt-get ${InstallScripts.REPAIR_FLAGS} || true\n")
        val updateTag = script.indexOf("echo '${D.STEP_UPDATE}'")
        val update = script.indexOf("apt-get ${InstallScripts.APT_OPTS} update\n")
        val installTag = script.indexOf("echo '${D.STEP_INSTALL}'")
        val install = script.indexOf("apt-get ${InstallScripts.APT_OPTS} \$reflag install python python-pip")
        val all = listOf(repairTag, dpkg, repair, updateTag, update, installTag, install)
        assertTrue(all.all { it >= 0 })
        assertEquals(all.sorted(), all)
        assertEquals(all.size, all.toSet().size)
        assertTrue(script.contains("exec </dev/null 1>&2"))
        assertTrue(script.contains("export LC_ALL=C"))
    }

    // Runs the real guard text with a fake apt-get that logs its arguments. PLAN is what the
    // simulation prints; SIMFAIL makes the simulation exit 100.
    private fun runRepairGuard(plan: String, simFails: Boolean = false): Triple<Int, String, List<String>> {
        val dir = java.nio.file.Files.createTempDirectory("fakeapt").toFile()
        try {
            val log = java.io.File(dir, "calls")
            val fake = java.io.File(dir, "apt-get")
            fake.writeText("#!/bin/sh\necho \"\$*\" >> '${log.path}'\n" +
                "if [ \"\$1\" = -s ]; then printf '%s\\n' \"\$PLAN\"; [ -n \"\$SIMFAIL\" ] && exit 100; fi\nexit 0\n")
            fake.setExecutable(true)
            val frag = InstallScripts.PIP_REPAIR_GUARD + "echo REACHED\n"
            val pb = ProcessBuilder("sh", "-c", frag).redirectErrorStream(true)
            pb.environment()["PATH"] = dir.path + ":" + System.getenv("PATH")
            pb.environment()["PLAN"] = plan
            if (simFails) pb.environment()["SIMFAIL"] = "1"
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            return Triple(code, out, if (log.exists()) log.readLines() else emptyList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun pipRepairGuardRefusesAPythonChange() {
        val (code, out, calls) = runRepairGuard("Inst python3.12 [3.12.3] (3.12.4 stable)")
        assertEquals(3, code)
        assertTrue(out.contains(D.PYTHON_CHANGE_MARKER))
        assertTrue(out.contains("Inst python3.12"))
        assertEquals(listOf("-s ${InstallScripts.REPAIR_FLAGS}".replace(Regex("\\s+"), " ").trim()),
            calls.map { it.replace(Regex("\\s+"), " ").trim() })
    }

    @Test fun pipRepairGuardRunsTheRepairWhenPythonStays() {
        val (code, out, calls) = runRepairGuard("0 upgraded, 0 newly installed, 0 to remove and 0 not upgraded.")
        assertEquals(0, code)
        assertTrue(out.contains("REACHED"))
        assertFalse(out.contains(D.PYTHON_CHANGE_MARKER))
        val norm = calls.map { it.replace(Regex("\\s+"), " ").trim() }
        val flags = InstallScripts.REPAIR_FLAGS.replace(Regex("\\s+"), " ").trim()
        assertEquals(listOf("-s $flags", flags), norm)
    }

    @Test fun pipRepairIsSkippedWhenTheSimulationFails() {
        val (code, out, calls) = runRepairGuard("E: Unable to correct problems", simFails = true)
        assertEquals(0, code)
        assertTrue(out.contains("REACHED"))
        assertTrue(out.contains("E: Unable to correct problems"))
        assertEquals(1, calls.size)
    }

    private class ScriptRun(val code: Int, val output: String, val aptCalls: List<String>)

    /**
     * Runs the whole Python install script with fake python, dpkg and apt-get. [listed] holds the packages dpkg
     * says are installed. apt-get prints [updateOutput] for update, and [installOutput] with [installCode] for install.
     */
    private fun runPythonInstall(
        pythonWorks: Boolean, pipWorks: Boolean, listed: Set<String>,
        updateOutput: String = "", installOutput: String = "", installCode: Int = 0,
    ): ScriptRun {
        val dir = java.nio.file.Files.createTempDirectory("fakeinstall").toFile()
        try {
            fun fake(name: String, body: String) =
                java.io.File(dir, name).apply { writeText("#!/bin/sh\n$body\n") }.setExecutable(true)
            val log = java.io.File(dir, "calls")
            fake("python", "case \"\$*\" in *pip*) exit ${if (pipWorks) 0 else 1};; *) exit ${if (pythonWorks) 0 else 127};; esac")
            fake("dpkg", "[ \"\$1\" = -s ] || exit 0\ncase \"\$2\" in ${(listed + "none").joinToString("|")}) echo 'Status: install ok installed';; *) exit 1;; esac")
            fake("apt-get", "echo \"\$*\" >> '${log.path}'\ncase \" \$* \" in\n" +
                "*' -f install '*) exit 0;;\n*' update '*) printf '%s\\n' \"\$UPDATE\"; exit 0;;\n" +
                "*' install '*) printf '%s\\n' \"\$INSTALL\"; exit $installCode;;\nesac")
            // No /proc scan: a real apt on the build machine must not make the script wait.
            val script = InstallScripts.PYTHON_INSTALL_SCRIPT.replace(InstallScripts.APT_BUSY_CHECK, "false")
            val pb = ProcessBuilder("sh", "-c", script).redirectErrorStream(true)
            pb.environment()["PATH"] = dir.path + ":" + System.getenv("PATH")
            pb.environment()["UPDATE"] = updateOutput
            pb.environment()["INSTALL"] = installOutput
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            return ScriptRun(proc.waitFor(), out, log.readLines().map { it.replace(InstallScripts.APT_OPTS, "").replace(Regex(" +"), " ").trim() })
        } finally {
            dir.deleteRecursively()
        }
    }

    private val repairCall = "--no-remove -f install"

    @Test fun missingPythonIsInstalledWithoutReinstall() {
        val run = runPythonInstall(pythonWorks = false, pipWorks = false, listed = emptySet())
        assertEquals(0, run.code)
        assertEquals(listOf(repairCall, "update", "install python python-pip", "clean"), run.aptCalls)
    }

    @Test fun damagedPythonIsReinstalled() {
        val run = runPythonInstall(pythonWorks = false, pipWorks = false, listed = setOf("python", "python-pip"))
        assertEquals(0, run.code)
        assertEquals(listOf(repairCall, "update", "--reinstall install python python-pip", "clean"), run.aptCalls)
    }

    @Test fun pythonFixedByTheRepairNeedsNoDownload() {
        val run = runPythonInstall(pythonWorks = true, pipWorks = true, listed = setOf("python", "python-pip"))
        assertEquals(0, run.code)
        assertEquals(listOf(repairCall), run.aptCalls)
    }

    @Test fun pythonFixedByTheRepairGetsOnlyPip() {
        val run = runPythonInstall(pythonWorks = true, pipWorks = false, listed = setOf("python"))
        assertEquals(0, run.code)
        assertEquals(
            listOf(repairCall, "update", "-s $repairCall", repairCall,
                "-s --no-install-recommends install python-pip", "--no-install-recommends install python-pip", "clean"),
            run.aptCalls,
        )
    }

    @Test fun pythonFixedByTheRepairIsNotUpgradedForPip() {
        val run = runPythonInstall(pythonWorks = true, pipWorks = false, listed = setOf("python"),
            installOutput = "Inst python [3.12.12-1] (3.13.1 stable)\nInst python-pip (26.0 stable)")
        assertEquals(3, run.code)
        assertEquals("-s --no-install-recommends install python-pip", run.aptCalls.last())
        assertEquals(D.Messages.PIP_WOULD_UPGRADE_PYTHON, failure(stderr = run.output))
    }

    // apt exits 0 here, having done nothing.
    @Test fun damagedPythonOfflineWithNoPackageListsFailsAndSaysNeedsInternet() {
        val run = runPythonInstall(false, false, setOf("python", "python-pip"), updateOutput = mainOffline,
            installOutput = "Reinstallation of python is not possible, it cannot be downloaded.")
        assertEquals(1, run.code)
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = run.output))
    }

    @Test fun damagedPythonOfflineWithPackageListsFailsAndSaysNeedsInternet() {
        val run = runPythonInstall(false, false, setOf("python", "python-pip"), updateOutput = mainOffline, installCode = 100,
            installOutput = "E: Failed to fetch https://packages.appdevforall.org/python.deb  Could not resolve 'packages.appdevforall.org'\n" +
                "E: Unable to fetch some archives, maybe run apt-get update or try with --fix-missing?")
        assertEquals(1, run.code)
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = run.output))
    }

    @Test fun onlyARealExitProvesThatPythonDoesNotWork() {
        assertEquals(D.Check.WORKS, D.checkResult(0, null))
        assertEquals(D.Check.FAILS, D.checkResult(127, null))
        assertEquals(D.Check.FAILS, D.checkResult(1, null))
        assertEquals(D.Check.UNKNOWN, D.checkResult(-1, "Command timed out after 20000ms"))
        assertEquals(D.Check.UNKNOWN, D.checkResult(-1, "Unexpected error: no memory"))
        assertEquals(D.Check.UNKNOWN, D.checkResult(137, null))
        assertEquals(D.Check.UNKNOWN, D.checkResult(143, null))
    }

    @Test fun upgradeOfPipIsNotTreatedAsASkippedReinstall() {
        val script = InstallScripts.PIP_INSTALL_SCRIPT
        val check = script.substringAfter("grep -q '${D.UPGRADE_NOT_SET}'").substringBefore("fi\n")
        assertFalse(check.contains("pipflag"))
        assertFalse(script.contains("grep -q ' reinstalled'"))
        assertTrue(script.contains("export LC_ALL=C"))
        assertTrue(InstallScripts.PYTHON_INSTALL_SCRIPT.contains("export LC_ALL=C"))
        val upgraded = "0 upgraded, 0 newly installed, 0 to remove and 89 not upgraded."
        assertFalse(upgraded.contains(D.UPGRADE_NOT_SET))
        val m = failure(stderr = steps(install = "1 upgraded, 0 newly installed, 0 to remove and 88 not upgraded."))
        assertFalse(m == D.Messages.NOT_ON_SERVER || m == D.Messages.NEEDS_INTERNET)
    }

    @Test fun termuxWickedResolveFailureWithWifiOffSaysNeedsInternet() {
        val host = "https://packages.appdevforall.org/apt/codeonthego-main/"
        val why = "Something wicked happened resolving 'packages.appdevforall.org:https' (7 - No address associated with hostname)"
        val update = "Err:1 $host stable InRelease\n  $why\nW: Failed to fetch $host" + "dists/stable/InRelease  $why"
        val install = "E: Failed to fetch ${host}python-pip_25.3_all.deb  $why\n" +
            "E: Unable to fetch some archives, maybe run apt-get update or try with --fix-missing?"
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = steps(update = update, install = install)))
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = steps(install = install)))
    }

    private val D_OPTS = InstallScripts.APT_OPTS.split(" ").toSet()

    @Test fun skippedReinstallIsNotARestartMessage() {
        val skipped = "Skipping python-pip, it is already installed and upgrade is not set.\n" +
            "0 upgraded, 0 newly installed, 0 to remove and 89 not upgraded."
        val m = failure(stderr = steps(update = "Reading package lists...", install = skipped))
        assertEquals(D.Messages.NOT_ON_SERVER, m)
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = steps(update = offlineUpdate, install = "E: ${D.NOT_REINSTALLED}")))
        assertEquals(D.Messages.NOT_ON_SERVER, failure(stderr = steps(install = "E: ${D.NOT_REINSTALLED}")))
    }

    @Test fun captivePortalSaysSignIn() {
        assertEquals(D.Messages.SIGN_IN, failure(stderr = steps(update = mainCaptive, install = unknownPackage)))
    }

    // ADFA-7636: a sign-in page's own certificate fails apt's check, in the update step or the install step.
    @Test fun certificateVerificationFailedSaysSignIn() {
        val why = "Certificate verification failed: The certificate is NOT trusted. The certificate issuer is unknown.  " +
            "Could not handshake: Error in the certificate verification."
        val update = "Err:1 https://packages.appdevforall.org stable InRelease\n  $why\n" +
            "W: Failed to fetch https://packages.appdevforall.org/dists/stable/InRelease  $why"
        val install = "E: Failed to fetch https://packages.appdevforall.org/pool/python.deb  $why\n" +
            "E: Unable to fetch some archives, maybe run apt-get update or try with --fix-missing?"
        assertEquals(D.Messages.SIGN_IN, failure(stderr = steps(update = update, install = unknownPackage)))
        assertEquals(D.Messages.SIGN_IN, failure(stderr = steps(install = install)))
    }

    // ADFA-7636, from #202's review (F02): the package ca-certificates is not a certificate failure.
    @Test fun caCertificatesDpkgErrorIsNotSignIn() {
        val install = "Setting up ca-certificates (20240203) ...\n" +
            "Updating certificates in /etc/ssl/certs...\n" +
            "dpkg: error processing package ca-certificates (--configure):\n" +
            " installed ca-certificates package post-installation script subprocess returned error exit status 1\n" +
            "E: Sub-process /usr/bin/dpkg returned an error code (1)"
        val msg = failure(stderr = steps(install = install))
        assertFalse(msg, msg == D.Messages.SIGN_IN)
        // The toast shortens the package name to fit: "...set up ca-certif…".
        assertTrue(msg, msg.startsWith("Failed to install Python: dpkg could not set up ca-cert"))
    }

    @Test fun deadMirrorWithRealDpkgErrorReportsDpkg() {
        assertEquals(
            "Failed to install Python: dpkg could not set up python",
            failure(stderr = steps(update = deadMirror, install = dpkgFailure)),
        )
    }

    @Test fun deadMirrorWithMainServer503ReportsFetchFailed() {
        val install = "E: Failed to fetch https://packages.appdevforall.org/pool/python.deb  503  Service Unavailable [IP: 1.2.3.4 443]\n" +
            "E: Unable to fetch some archives, maybe run apt-get update or try with --fix-missing?"
        assertEquals(D.Messages.FETCH_FAILED, failure(stderr = steps(update = deadMirror, install = install)))
    }

    @Test fun deadMirrorAloneDoesNotMakeAMissingPackageNeedInternet() {
        assertEquals(D.Messages.NOT_ON_SERVER, failure(stderr = steps(update = deadMirror, install = unknownPackage)))
    }

    @Test fun repairStepErrBlockWithUnrelatedInstallErrorReportsTheInstallError() {
        val repair = "Err:1 https://packages.appdevforall.org stable InRelease\n  Could not resolve 'packages.appdevforall.org'\n" +
            "E: Packages need to be removed but remove is disabled."
        assertEquals(
            "Failed to install Python: dpkg could not set up python",
            failure(stderr = steps(repair = repair, install = dpkgFailure)),
        )
    }

    @Test fun repairErrorIsReportedWhenInstallStepSaysNothing() {
        val repair = "dpkg: error processing package foo (--configure):"
        assertEquals("Failed to install Python: dpkg could not set up foo", failure(stderr = steps(repair = repair)))
    }

    @Test fun updateReasonIsUsedWhenNothingElseFailed() {
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = steps(update = mainOffline)))
        assertEquals(D.Messages.SIGN_IN, failure(stderr = steps(update = mainCaptive)))
    }

    @Test fun missingPackageWithNoUpdateProblemIsNotOnServer() {
        assertEquals(D.Messages.NOT_ON_SERVER, failure(stderr = "$I\nE: Unable to locate package python"))
    }

    @Test fun pipWouldChangePython() {
        assertEquals(D.Messages.PIP_WOULD_UPGRADE_PYTHON, failure(stderr = D.PYTHON_CHANGE_MARKER))
    }

    @Test fun pythonPlanPatternCatchesPythonPackagesOnly() {
        val re = Regex(D.PYTHON_PLAN_PATTERN)
        listOf("Inst python [1] (2 x)", "Inst python3.12 [1] (2 x)", "Remv python3 [1]",
            "Inst libpython3.12-stdlib [1] (2 x)", "Purg libpython3-dev [1]").forEach { assertTrue(it, re.containsMatchIn(it)) }
        listOf("Inst python-pip (1 x)", "Inst clang (1 x)", "Conf python-pip (1 x)").forEach { assertFalse(it, re.containsMatchIn(it)) }
    }

    // Item 33: only a real network failure says "needs internet".
    @Test fun noNetworkSaysNeedsInternet() {
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = "E: Failed to fetch http://x/y Temporary failure resolving 'x'"))
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = steps(update = "W: Could not resolve 'packages.appdevforall.org'")))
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
            D.Messages.PYTHON_NOT_WORKING, D.Messages.PYTHON_CHECK_FAILED,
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

    // F01: dpkg gives the reason on an indented line under its "error processing" line.
    @Test fun storageFullOnIndentedDpkgLineIsReported() {
        val stderr = "$I\ndpkg: error processing archive /var/cache/apt/archives/python3.deb (--unpack):\n" +
            " cannot copy extracted data for './usr/bin/python3': No space left on device\n" +
            "E: Sub-process /usr/bin/dpkg returned an error code (1)"
        assertEquals(D.Messages.NO_STORAGE, failure(stderr = stderr))
    }

    // F02: the once-per-launch notice is spent only when a screen can show it.
    @Test fun pipNoticeIsNotLostWhenNoScreen() {
        val flag = java.util.concurrent.atomic.AtomicBoolean(false)
        val m = D.Messages.PIP_WOULD_UPGRADE_PYTHON
        assertFalse(D.mayShow(m, screenAvailable = false, pipNoticeShown = flag))
        assertFalse(flag.get())
        assertTrue(D.mayShow(m, screenAvailable = true, pipNoticeShown = flag))
        assertFalse(D.mayShow(m, screenAvailable = true, pipNoticeShown = flag))
        assertTrue(D.mayShow(D.Messages.DOWNLOADING, screenAvailable = true, pipNoticeShown = flag))
    }

    // F03: apt and pip wording for a dead connection.
    @Test fun connectionTimeoutAndFailedMeanNoNetwork() {
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = "$I\nE: Connection timed out while fetching"))
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = "$I\nE: Connection failed [IP: 1.2.3.4 443]"))
        assertEquals(D.Messages.NEEDS_INTERNET, failure(stderr = "$I\nE: Failed to fetch x  connection timed out"))
        // Unrelated text is not caught.
        assertFalse(failure(stderr = "$I\nE: The test timed out").contains("internet"))
        assertFalse(failure(stderr = "$I\nE: Package connection-manager failed").contains("internet"))
    }
}
