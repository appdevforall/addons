package com.appdevforall.python.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Runs the real requirements install script with fake python, dpkg, apt-get, apt-cache and df. */
class NativePackagesTest {

    private class Run(val code: Int, val stdout: String, val stderr: String, val calls: List<String>) {
        val apt get() = calls.filter { it.startsWith("apt-get") }
        val installs get() = apt.filter { " install " in it && " -s " !in it }
        fun message() = TestRecovery.installFailureMessage(code, null, stderr, "Run", stdout)
    }

    /**
     * [havePip] are the packages pip finds, [dpkgStatus] what dpkg says of each python-* package, [offered] what apt has.
     * apt-get's simulation prints [plan]; its install prints [installOutput] and exits with [installCode].
     */
    private fun run(
        requirements: String?, havePip: Set<String> = emptySet(), dpkgStatus: Map<String, String> = emptyMap(),
        offered: Set<String> = setOf("python-numpy", "python-torch"), freeKb: String = "9000000", plan: String = "",
        installOutput: String = "", installCode: Int = 0, pipCode: Int = 0,
    ): Run {
        val dir = Files.createTempDirectory("native").toFile()
        try {
            val bin = File(dir, "bin").apply { mkdirs() }
            val project = File(dir, "project").apply { mkdirs() }
            val log = File(dir, "calls")
            fun words(names: Set<String>) = (names + "none").joinToString("|")
            fun fake(name: String, body: String) = File(bin, name).apply {
                writeText("#!/bin/sh\necho \"$name \$*\" >> '${log.path}'\n$body\n")
            }.setExecutable(true)
            fake("python", "case \"\$*\" in *' show '*) for n; do :; done; case \"\$n\" in ${words(havePip)}) exit 0;; esac; exit 1;; esac\n" +
                "echo 'pip output'; exit $pipCode")
            fake("dpkg", "[ \"\$1\" = -s ] || exit 0\ncase \"\$2\" in\n" +
                dpkgStatus.entries.joinToString("") { "${it.key}) echo 'Status: ${it.value}';;\n" } + "*) exit 1;; esac")
            fake("apt-cache", "case \"\$2\" in ${words(offered)}) exit 0;; esac; exit 100")
            fake("df", "echo 'Filesystem 1024-blocks Used Available Capacity Mounted on'; echo '/dev/x 100 50 $freeKb 50% /data'")
            fake("apt-get", "case \" \$* \" in *' -s '*) printf '%s\\n' \"\$PLAN\";; *' install '*) printf '%s\\n' \"\$INSTALL\"; exit $installCode;; esac")
            if (requirements != null) File(project, "requirements.txt").writeText(requirements)
            val script = InstallScripts.requirementsInstall("\"/wheels\"").replace(InstallScripts.APT_BUSY_CHECK, "false")
            val err = File(dir, "err")
            val pb = ProcessBuilder("sh", "-c", script).directory(project).redirectError(err)
            pb.environment()["PATH"] = bin.path + ":" + System.getenv("PATH")
            pb.environment()["PLAN"] = plan
            pb.environment()["INSTALL"] = installOutput
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            return Run(proc.waitFor(), out, err.readText(), log.readLines().map { it.replace(InstallScripts.APT_OPTS, "").replace(Regex(" +"), " ").trim() })
        } finally {
            dir.deleteRecursively()
        }
    }

    private val pipCall = "python -m pip install --disable-pip-version-check --only-binary numpy,torch --find-links /wheels -r requirements.txt"

    @Test fun listedPackagesComeFromAptAndThenPipRuns() {
        val run = run("flask\nnumpy\ntorch\n")
        assertEquals(0, run.code)
        assertEquals(
            listOf("apt-get update", "apt-get -s --reinstall install python-numpy python-torch",
                "apt-get -o Dpkg::Use-Pty=0 --reinstall install python-numpy python-torch", "apt-get clean"),
            run.apt,
        )
        assertEquals(pipCall, run.calls.last())
        // The sync on project open looks for this in stdout; pip's own output must stay there too.
        assertTrue(run.stdout, run.stdout.contains("Successfully installed python-numpy python-torch"))
        assertTrue(run.stdout, run.stdout.contains("pip output"))
        assertFalse(run.stderr, run.stderr.contains("@@"))
    }

    @Test fun everyWayToListAPackageIsRecognized() {
        for (line in listOf("numpy", "NumPy", "  numpy  ", "numpy>=2", "numpy == 2.2.5", "numpy~=2.2", "numpy<3,>=2", "numpy!=2.0",
            "numpy; python_version > '3'", "numpy # maths", "numpy[extra]", "numpy\r")) {
            assertEquals(line, listOf("apt-get -o Dpkg::Use-Pty=0 --reinstall install python-numpy"), run("flask\n$line\nsix").installs)
        }
        assertEquals("no final newline", listOf("apt-get -o Dpkg::Use-Pty=0 --reinstall install python-torch"), run("torch").installs)
    }

    @Test fun otherRequirementsNeverTouchApt() {
        for (text in listOf("flask\ngunicorn\n", "", "# numpy\n", "numpy-financial\ntorchvision\n", "numpydoc\nmy-numpy\n", "numpy_x\ntorch.x\n",
            "numpy @ https://example.org/numpy.whl\n", null)) {
            val run = run(text)
            assertEquals(text, 0, run.code)
            assertEquals(text, listOf(pipCall), run.calls)
        }
    }

    @Test fun installedPackagesNeverTouchApt() {
        val run = run("numpy\ntorch\n", havePip = setOf("numpy", "torch"), dpkgStatus = mapOf("python-numpy" to "install ok installed"))
        assertEquals(emptyList<String>(), run.apt)
        assertEquals(pipCall, run.calls.last())
        assertFalse(run.stdout.contains("Successfully installed"))
    }

    @Test fun anInstallStoppedHalfwayIsRepeated() {
        for (status in listOf("install ok half-installed", "install ok unpacked", "install ok half-configured")) {
            val run = run("torch\n", havePip = setOf("torch"), dpkgStatus = mapOf("python-torch" to status))
            assertEquals(status, listOf("apt-get -o Dpkg::Use-Pty=0 --reinstall install python-torch"), run.installs)
        }
    }

    @Test fun packagesAptDoesNotOfferAreLeftToPip() {
        val none = run("numpy\n", offered = emptySet())
        assertEquals(0, none.code)
        assertEquals(listOf("apt-get update"), none.apt)
        assertEquals(pipCall, none.calls.last())
        assertEquals(listOf("apt-get -o Dpkg::Use-Pty=0 --reinstall install python-numpy"), run("numpy\ntorch\n", offered = setOf("python-numpy")).installs)
    }

    @Test fun lowStorageStopsPyTorchAndSaysSo() {
        val run = run("torch\n", freeKb = "1048575")
        assertEquals(1, run.code)
        assertEquals(emptyList<String>(), run.installs)
        assertFalse(pipCall in run.calls)
        assertEquals("Install failed: Not enough storage for PyTorch. Free 1 GB.", run.message())
        assertEquals(1, run("torch\n", freeKb = "1048576").installs.size)
        assertEquals("NumPy is small", 1, run("numpy\n", freeKb = "200000").installs.size)
        assertEquals("unreadable df", 1, run("torch\n", freeKb = "").installs.size)
    }

    @Test fun aPlanThatChangesPythonIsRefused() {
        val run = run("numpy\n", plan = "Inst python [3.12.12-1] (3.13.1 stable)\nInst python-numpy (2.3 stable)")
        assertEquals(1, run.code)
        assertEquals(emptyList<String>(), run.installs)
        assertEquals("Install failed: Update Python in the Terminal first.", run.message())
        assertEquals(1, run("numpy\n", plan = "Inst libopenblas (0.3 stable)\nInst python-numpy (2.2 stable)").installs.size)
    }

    @Test fun aFailedAptInstallShowsItsCause() {
        val offline = run("numpy\n", installCode = 100, installOutput = "Err:1 https://packages.appdevforall.org stable\n" +
            "E: Failed to fetch https://packages.appdevforall.org/numpy.deb  Something wicked happened resolving 'packages.appdevforall.org:443' (7 - No address associated with hostname)\n" +
            "E: Unable to fetch some archives, maybe run apt-get update or try with --fix-missing?")
        assertEquals(1, offline.code)
        assertFalse(pipCall in offline.calls)
        assertEquals("No internet. Connect, then tap Run again.", offline.message())
        val broken = run("numpy\n", installCode = 100, installOutput = "dpkg: error processing package python-numpy (--unpack):\nE: Sub-process dpkg returned an error code (1)")
        assertTrue(broken.message(), broken.message().startsWith("Install failed: dpkg: error"))
    }

    @Test fun pipFailureIsStillReported() {
        assertEquals(4, run("numpy\n", pipCode = 4).code)
    }
}
