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
    private val REQUIREMENT_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*")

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
     * True when [module] belongs to the student's own project rather than to a pip package: a `<name>.py` file or a
     * `<name>` folder in the project folder or its `src` folder, or, when no such file exists (a renamed main.py), the
     * test file is named for it (`test_<name>.py` or `<name>_test.py`) and requirements.txt doesn't list a package
     * of that name. Only the top-level name is looked at.
     */
    fun isOwnModule(root: File, module: String, testPath: String, requirements: String?): Boolean {
        val top = module.substringBefore('.')
        if (listOf(root, File(root, "src")).any { File(it, "$top.py").isFile || File(it, top).isDirectory }) return true
        val testName = File(testPath).name.removeSuffix(".py")
        val named = testName.removePrefix("test_") == top && testName != top ||
            testName.removeSuffix("_test") == top && testName != top
        return named && normalize(top) !in requirementNames(requirements)
    }

    /** Package names listed in a requirements.txt, lower-cased with `_` and `.` as `-`. */
    fun requirementNames(requirements: String?): Set<String> =
        requirements?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("-") }
            ?.mapNotNull { REQUIREMENT_NAME.find(it)?.value?.let(::normalize) }
            ?.toSet() ?: emptySet()

    private fun normalize(name: String): String = name.lowercase().replace('_', '-').replace('.', '-')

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

    /** Tells the student the missing module is their own file, so no install is started. */
    fun ownModuleMessage(module: String): String {
        val top = module.substringBefore('.')
        return "Can't import $top. It looks like your own file, not a package. " +
            "Check that $top.py is in the project folder, then tap Run tests again."
    }
}
