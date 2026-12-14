package com.appdevforall.python.plugin

import java.io.File

/** A pytest collection error caused by a missing module, and the test file that hit it. */
internal class CollectionImportError(val module: String, val testPath: String)

/**
 * Pure decisions behind Run tests recovery, kept free of Android types so they can be unit tested.
 */
internal object TestRecovery {

    /** Exit code of the module probe when the module is not installed; any other failure means "could not tell". */
    const val PROBE_NOT_FOUND = 3

    private val MODULE_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")
    private val COLLECTION_HEADER = Regex("(?m)^_+ ERROR collecting (.+?) _+$")
    private val SECTION_END = Regex("(?m)^(?:_+ .+ _+|={3,}.*)$")
    private val MISSING_MODULE = Regex("(?m)^E\\s+(?:ModuleNotFoundError|ImportError): No module named '([^']+)'")

    private val OFFLINE_SIGNS = listOf(
        "Failed to establish a new connection",
        "Temporary failure in name resolution",
        "Network is unreachable",
        "Connection refused",
        "Connection timed out",
        "Connection aborted",
        "NewConnectionError",
        "ReadTimeoutError",
        "Name or service not known",
        "ProxyError",
    )

    fun isPlainModuleName(module: String): Boolean = MODULE_NAME.matches(module)

    /** The first collection error in pytest [output] that names a missing module, or null. */
    fun collectionImportError(output: String): CollectionImportError? =
        COLLECTION_HEADER.findAll(output).firstNotNullOfOrNull { header ->
            val rest = output.substring(header.range.last + 1)
            val section = rest.substring(0, SECTION_END.find(rest)?.range?.first ?: rest.length)
            MISSING_MODULE.find(section)?.let { CollectionImportError(it.groupValues[1], header.groupValues[1]) }
        }

    /**
     * The path of the student's own module when the project itself provides [module]: `<name>.py` or a `<name>` folder
     * holding `__init__.py`, in the project folder or its `src` folder (as a path relative to [root]). Null when
     * the project doesn't provide it, which includes a renamed file that no longer exists. Only the top-level name
     * is looked at.
     */
    fun ownPath(root: File, module: String): String? {
        val top = module.substringBefore('.')
        for ((dir, prefix) in listOf(root to "", File(root, "src") to "src/")) {
            if (File(dir, "$top.py").isFile) return "$prefix$top.py"
            if (File(dir, "$top/__init__.py").isFile) return "$prefix$top/"
        }
        return null
    }

    /** True when the failing test file is named for the module (`test_<name>.py` or `<name>_test.py`). Used only to pick a message. */
    fun nameMatchesTest(module: String, testPath: String): Boolean {
        val top = module.substringBefore('.')
        val name = File(testPath).name.removeSuffix(".py")
        return name == "test_$top" || name == "${top}_test"
    }

    /** The message when the module is still missing after the requirements install. The name never decides to skip the install. */
    fun stillMissingMessage(module: String, testPath: String, retryLabel: String): String {
        val top = module.substringBefore('.')
        return if (nameMatchesTest(module, testPath)) {
            "Can't import $top. If $top is your own file, check its name; if it's a package, add it to requirements.txt."
        } else {
            "requirements.txt doesn't install $module. Add the package that provides it, then tap $retryLabel again."
        }
    }

    /** The message when the project has the module's file but Python still can't import it. */
    fun ownFileMessage(module: String, path: String): String =
        "Can't import ${module.substringBefore('.')}, though $path exists. Check that file for the error shown above."

    /** The message when the module is installed but importing it still fails. */
    fun installedButFailingMessage(module: String): String =
        "${module.substringBefore('.')} is installed, but importing it still fails. Check the error above."

    /** Shell that prints why pytest found nothing to run (exit code 5). Skips the folders pytest skips. */
    fun noTestsShell(): String =
        "if [ -n \"\$(find . -type d \\( -name venv -o -name .venv -o -name build -o -name dist " +
            "-o -name node_modules -o -name '.?*' \\) -prune -o -type f " +
            "\\( -name 'test_*.py' -o -name '*_test.py' \\) -print | head -n 1)\" ]; then " +
            "echo 'pytest found no tests to run. Start each test function name with test_, then tap Run tests again. " +
            "If they already do, a pytest setting may be hiding them.'; " +
            "else echo 'No tests yet. Add a file named test_<name>.py with functions " +
            "named test_<name>, then tap Run tests again.'; fi"

    /** What a tap on a test failure should do for one module, tracked so one install runs per module and requirements.txt state. */
    enum class Claim { CLAIMED, INSTALLING, INSTALLED }

    /**
     * One entry per "project:module" key: installing, or installed as of one requirements.txt [stamp]. A key is claimed
     * with one atomic put, and finished in one step, so no second install starts and no tap is told the wrong thing.
     * An installed key is claimed again when requirements.txt has changed since.
     */
    class InstallTracker {
        private class State(val installing: Boolean, val stamp: String)

        private val states = java.util.concurrent.ConcurrentHashMap<String, State>()

        fun claim(key: String, stamp: String): Claim {
            val mine = State(true, stamp)
            val prev = states.putIfAbsent(key, mine) ?: return Claim.CLAIMED
            if (prev.installing) return Claim.INSTALLING
            return if (prev.stamp != stamp && states.replace(key, prev, mine)) Claim.CLAIMED else Claim.INSTALLED
        }

        /** Ends a claim: installed keeps the key until requirements.txt changes; otherwise the key is released for a retry. */
        fun finish(key: String, stamp: String, installed: Boolean) {
            if (installed) states[key] = State(false, stamp) else states.remove(key)
        }
    }

    /** A cheap change marker for requirements.txt; empty when there is none. */
    fun requirementsStamp(file: File): String = if (file.isFile) "${file.lastModified()}:${file.length()}" else ""

    /** Shell command that exits 0 when [module]'s top-level package is installed and [PROBE_NOT_FOUND] when it is not. Never imports it. */
    fun moduleCheckScript(root: File, module: String, singleQuote: (String) -> String): String {
        val top = module.substringBefore('.')
        return "cd ${singleQuote(root.absolutePath)} && python -c " +
            "'import importlib.util, sys; sys.exit(0 if importlib.util.find_spec(\"$top\") else $PROBE_NOT_FOUND)'"
    }

    /** True or false when the probe settled it, null when it timed out or failed for another reason. */
    fun probeVerdict(succeeded: Boolean, exitCode: Int?): Boolean? = when {
        succeeded -> true
        exitCode == PROBE_NOT_FOUND -> false
        else -> null
    }

    /** What to tell the student when the recovery install failed. */
    fun installFailureMessage(exitCode: Int, error: String?, stderr: String, retryLabel: String): String {
        val text = (error.orEmpty() + "\n" + stderr)
        val detail = text.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() && !it.startsWith("WARNING") }
            ?.removePrefix("ERROR:")?.trim()?.take(90)
        val offline = OFFLINE_SIGNS.any { text.contains(it, ignoreCase = true) }
        return when {
            offline -> "Dependency install failed. It needs an internet connection. Connect, then tap $retryLabel again."
            text.contains("No matching distribution found") ->
                "Dependency install failed: ${detail ?: "no matching package"}. Check the package names in requirements.txt."
            detail != null -> "Dependency install failed: $detail"
            else -> "Dependency install failed (exit $exitCode)."
        }
    }
}
