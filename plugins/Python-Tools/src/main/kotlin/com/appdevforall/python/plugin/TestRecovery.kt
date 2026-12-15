package com.appdevforall.python.plugin

import java.io.File

/** A pytest collection error (a test file or conftest.py) caused by a missing module. */
internal class CollectionImportError(val module: String)

/**
 * Pure decisions behind Run tests recovery, kept free of Android types so they can be unit tested.
 */
internal object TestRecovery {

    /** Exit code of the module probe when the module is not installed; any other failure means "could not tell". */
    const val PROBE_NOT_FOUND = 3

    private val MODULE_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")
    /** pytest exits 2 when collection errors stop the run, and 4 when conftest.py fails to import. */
    private val COLLECTION_EXIT_CODES = setOf(2, 4)
    private val COLLECTION_HEADER = Regex("(?m)^(?:_+ ERROR collecting .+? _+|ImportError while loading conftest '.+'\\.)$")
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

    /**
     * The first collection error in pytest [output] that names a missing module, or null. Only exit codes 2 and 4 count:
     * exit 1 means tests ran and failed, and a failing test's output can print text that looks like a collection error.
     */
    fun collectionImportError(exitCode: Int, output: String): CollectionImportError? {
        if (exitCode !in COLLECTION_EXIT_CODES) return null
        return COLLECTION_HEADER.findAll(output).firstNotNullOfOrNull { header ->
            val rest = output.substring(header.range.last + 1)
            val section = rest.substring(0, SECTION_END.find(rest)?.range?.first ?: rest.length)
            MISSING_MODULE.find(section)?.let { CollectionImportError(it.groupValues[1]) }
        }
    }

    /** The two cases where the project's files say for sure what is wrong. Anything else gets [genericMessage]. */
    sealed class Resolution {
        /** The whole dotted path exists in the project folder ([path] is a file, or a package folder ending in `/`). */
        class Own(val path: String) : Resolution()

        /** The packages exist in the project folder, but [path] (the next part) doesn't, and nothing else shares the top name. */
        class MissingPart(val path: String) : Resolution()
    }

    /**
     * Walks the dotted [module] from the project folder through regular packages (folders with `__init__.py`). Returns
     * null when unsure: the top name isn't in the project folder, a folder has no `__init__.py` (namespace packages can
     * merge with other folders), a part is a `.py` file, or a part is missing while the top name also exists elsewhere
     * (for example under `src/`, which a pytest `pythonpath` setting can put first).
     */
    fun resolve(root: File, module: String): Resolution? {
        val parts = module.split('.')
        var dir = root
        var rel = ""
        for ((i, part) in parts.withIndex()) {
            val folder = File(dir, part)
            val isPackage = File(folder, "__init__.py").isFile
            val last = i == parts.lastIndex
            when {
                // A package wins over a module of the same name, as in Python.
                isPackage && last -> return Resolution.Own("$rel$part/")
                last && File(dir, "$part.py").isFile -> return Resolution.Own("$rel$part.py")
                isPackage -> {
                    dir = folder
                    rel = "$rel$part/"
                }
                i > 0 && !folder.exists() && !File(dir, "$part.py").exists() &&
                    locations(root, parts.first()) == listOf(File(root, parts.first())) ->
                    return Resolution.MissingPart("$rel$part.py")
                else -> return null
            }
        }
        return null
    }

    /** Folders pytest and Python tooling never hold the student's own modules in; a venv holds every installed package. */
    private val SKIPPED_DIRS = setOf("venv", ".venv", "build", "dist", "node_modules", "__pycache__", "site-packages", "CVS")

    private fun skipped(dir: File): Boolean =
        dir.name in SKIPPED_DIRS || dir.name.startsWith(".") || dir.name.endsWith(".egg") || File(dir, "pyvenv.cfg").exists()

    /** Every `<name>.py` file and `<name>` folder in the project, at any depth, outside virtual environments and build folders. */
    fun locations(root: File, name: String): List<File> =
        root.walkTopDown()
            .maxDepth(MAX_DEPTH)
            .onEnter { it == root || !skipped(it) }
            .filter { it != root && (it.name == "$name.py" && it.isFile || it.name == name && it.isDirectory) }
            .toList()

    private const val MAX_DEPTH = 12

    /** True when nothing in the project has the module's top name, so it can only come from an installed package. */
    fun mayBeAPackage(root: File, module: String): Boolean = locations(root, module.substringBefore('.')).isEmpty()

    /** The message when the module's whole path exists in the project but Python still can't import it. */
    fun ownFileMessage(module: String, path: String): String = "Can't import $module, though $path exists. See the error above."

    fun missingPartMessage(module: String, path: String): String = "Can't import $module: $path is missing."

    /** For every case the project's files don't settle, and when requirements.txt didn't provide the module. */
    fun genericMessage(module: String): String = "Can't import $module. Check its name or add it to requirements.txt."

    /** The message when the module is installed but importing it still fails. */
    fun installedButFailingMessage(module: String): String =
        "${module.substringBefore('.')} is installed, but importing it still fails. Check the error above."

    /** Shell that prints why pytest found nothing to run (exit code 5). Skips the folders pytest skips. */
    fun noTestsShell(): String =
        "if [ -n \"\$(find . -type d \\( -name venv -o -name .venv -o -name build -o -name dist " +
            "-o -name node_modules -o -name '*.egg' -o -name CVS -o -name '.?*' " +
            "-o -exec sh -c 'test -e \"\$1/pyvenv.cfg\"' _ {} \\; \\) -prune -o -type f " +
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

    /** A content hash of requirements.txt, so an edit that keeps the size and time still counts; empty when there is none. */
    fun requirementsStamp(file: File): String =
        if (file.isFile) {
            java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        } else {
            ""
        }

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
