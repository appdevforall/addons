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

    /** Starts of pip lines that don't say what failed: warnings, notes, hints, and the frame around a subprocess's output. */
    private val PIP_ASIDES = listOf("WARNING", "note:", "hint:", "[notice]", "\u2570", "\u2502", "\u00d7")

    /** Text in pip's ERROR: lines that only send the reader to a help page; the ERROR: line before says what failed. */
    private val PIP_POINTERS = listOf("ResolutionImpossible", "for help visit")

    /** [line] without its `ERROR:` or `error:` prefix, however many times it is repeated. */
    private fun withoutErrorPrefix(line: String): String {
        var rest = line
        while (rest.startsWith("ERROR:", ignoreCase = true)) rest = rest.substring("ERROR:".length).trim()
        return rest
    }

    /** Text in pip's stderr when requirements can't be installed together. */
    private val CONFLICT_SIGNS = listOf("conflicting dependencies", "ResolutionImpossible")

    /**
     * pip's header, on stdout, above one indented line per requirement in a conflict, up to a blank line. Its stderr
     * line can name only "-r requirements.txt (line 2)", so these lines are the ones that name the packages.
     */
    private const val CONFLICT_CAUSES = "The conflict is caused by:"

    private const val DEPENDS_ON = " depends on "

    /** The end of pip's "Cannot install X and Y" line; without it, both requirements fit a toast more often. */
    private const val CONFLICT_REASON = " because these package versions have conflicting dependencies."

    /** pip's line for a requirement no index or wheel folder has; group 1 is the requirement as written. */
    private val NO_DISTRIBUTION = Regex("No matching distribution found for (\\S+)")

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
    fun resolve(root: File, module: String, maxEntries: Int = MAX_ENTRIES): Resolution? {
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
                    locations(root, parts.first(), maxEntries).let { !it.capped && it.matches == listOf(File(root, parts.first())) } ->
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

    /** What [locations] found. [capped] means the walk stopped early, so [matches] may be incomplete. */
    class Search(val matches: List<File>, val capped: Boolean)

    /**
     * Every `<name>.py` file and `<name>` folder in the project, at most [MAX_DEPTH] levels down, outside virtual
     * environments and build folders; such a folder is itself a match only when it holds `__init__.py`. Symlinked
     * folders are not entered, so a link to an ancestor can't loop. After [maxEntries] entries are visited the walk
     * stops and the result is marked [Search.capped].
     */
    fun locations(root: File, name: String, maxEntries: Int = MAX_ENTRIES): Search {
        val found = mutableListOf<File>()
        var visited = 0
        val pending = ArrayDeque<Pair<File, Int>>()
        pending.addLast(root to 0)
        while (pending.isNotEmpty()) {
            val (dir, depth) = pending.removeLast()
            val children = dir.listFiles()?.sortedBy { it.name } ?: continue
            for (child in children) {
                if (++visited > maxEntries) return Search(found, capped = true)
                val isDir = child.isDirectory
                // A skipped folder matches only as a regular package: build/ holding output isn't the student's code, but
                // build/ with an __init__.py is, and resolve() needs it found to say which part is missing.
                if (child.name == "$name.py" && child.isFile ||
                    child.name == name && isDir && (!skipped(child) || File(child, "__init__.py").isFile)
                ) {
                    found += child
                }
                if (isDir && depth + 1 < MAX_DEPTH && !java.nio.file.Files.isSymbolicLink(child.toPath()) && !skipped(child)) {
                    pending.addLast(child to depth + 1)
                }
            }
        }
        return Search(found, capped = false)
    }

    private const val MAX_DEPTH = 12

    /** Entries visited before the project-tree search gives up and the answer is "unsure". */
    const val MAX_ENTRIES = 5000

    /** Longest text the messages below may produce: `notify` adds the prefix, and the whole toast must fit. */
    const val MAX_MESSAGE = InstallDiagnostics.MAX_TOAST_BODY

    /** [text] cut to [max] characters with its middle replaced by an ellipsis, so both ends stay readable. */
    internal fun ellipsize(text: String, max: Int): String {
        if (text.length <= max) return text
        if (max <= 1) return "\u2026".take(max)
        val tail = (max - 1) / 2
        return text.take(max - 1 - tail) + "\u2026" + text.takeLast(tail)
    }

    /** [text] cut to [max] characters at its end, for text whose start says the most. */
    private fun endCut(text: String, max: Int): String = when {
        text.length <= max -> text
        max <= 1 -> "\u2026".take(maxOf(max, 0))
        else -> text.take(max - 1) + "\u2026"
    }

    /** Splits [budget] characters between two values, giving unused room to the longer one. */
    private fun share(a: String, b: String, budget: Int): Pair<String, String> {
        var ba = budget / 2
        var bb = budget - ba
        if (a.length < ba) { bb += ba - a.length; ba = a.length } else if (b.length < bb) { ba += bb - b.length; bb = b.length }
        return ellipsize(a, ba) to ellipsize(b, bb)
    }

    /** The message when the module's whole path exists in the project but Python still can't import it. */
    fun ownFileMessage(module: String, path: String): String {
        val fixed = "Can't import , though  exists.".length
        val (m, p) = share(module, path, MAX_MESSAGE - fixed)
        return "Can't import $m, though $p exists."
    }

    fun missingPartMessage(module: String, path: String): String {
        val fixed = "Can't import : ".length + " is missing.".length
        val (m, p) = share(module, path, MAX_MESSAGE - fixed)
        return "Can't import $m: $p is missing."
    }

    /** When the project search hit its cap, and when the requirements.txt install didn't provide the module. */
    fun genericMessage(module: String): String =
        "Can't import ${ellipsize(module, MAX_MESSAGE - "Can't import . Is it in requirements.txt?".length)}. Is it in requirements.txt?"

    /**
     * When a file or folder elsewhere in the project has the module's top name: under `src/`, in another test folder, a
     * namespace folder, or a data folder that happens to share a package's name. Which one is meant can't be told.
     */
    fun elsewhereMessage(module: String): String =
        "Can't import ${ellipsize(module, MAX_MESSAGE - "Can't import . Check its name and folder.".length)}. Check its name and folder."

    /** When nothing in the project has the module's name and there is no requirements.txt to install it from. */
    fun noRequirementsMessage(module: String): String =
        "Can't import ${ellipsize(module, MAX_MESSAGE - "Can't import . Add it to requirements.txt.".length)}. Add it to requirements.txt."

    /** The message when the module is installed but importing it still fails. */
    fun installedButFailingMessage(module: String): String =
        ellipsize(module.substringBefore('.'), MAX_MESSAGE - " is installed but fails to import. See above.".length) +
            " is installed but fails to import. See above."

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

    /** pip's first "X 1.0 depends on Y>=2" line under [CONFLICT_CAUSES] in [output], or null. */
    private fun conflictCause(output: String): String? =
        output.lines().dropWhile { it.trim() != CONFLICT_CAUSES }.drop(1)
            .takeWhile { it.isNotBlank() }
            .map { it.trim() }
            .firstOrNull { it.contains(DEPENDS_ON) }

    /**
     * [cause] in at most [max] characters. Each side of "depends on" starts with a package name, so each is cut at its
     * end, and the required package keeps at least half the room.
     */
    private fun fitCause(cause: String, max: Int): String {
        if (cause.length <= max) return cause
        val dependent = cause.substringBefore(DEPENDS_ON)
        val required = cause.substringAfter(DEPENDS_ON)
        val room = max - DEPENDS_ON.length
        val forDependent = minOf(dependent.length, room - minOf(required.length, room / 2))
        return endCut(dependent, forDependent) + DEPENDS_ON + endCut(required, room - forDependent)
    }

    /**
     * What to tell the student when the recovery install failed. pip writes its ERROR: lines to [stderr] and the lines
     * that say why requirements conflict to [stdout]; only those are read from [stdout].
     */
    fun installFailureMessage(exitCode: Int, error: String?, stderr: String, retryLabel: String, stdout: String = ""): String {
        val text = (error.orEmpty() + "\n" + stderr)
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // pip can end a failure with note: and hint: lines that only point back; its ERROR: or error: line says what failed.
        val detail = (lines.lastOrNull { it.startsWith("ERROR:") && PIP_POINTERS.none { p -> it.contains(p) } }
            ?: lines.lastOrNull { it.startsWith("error:") }
            ?: lines.lastOrNull { line -> PIP_ASIDES.none { line.startsWith(it) } })
            ?.let(::withoutErrorPrefix)
            ?.removeSuffix(CONFLICT_REASON)
        val offline = OFFLINE_SIGNS.any { text.contains(it, ignoreCase = true) }
        val notFound = NO_DISTRIBUTION.find(text)?.groupValues?.get(1)
        val cause = if (CONFLICT_SIGNS.any { text.contains(it) }) conflictCause(stdout + "\n" + text) else null
        val failed = "Install failed: "
        return when {
            // The label is a button name of at most 20 characters, so this fits without cutting it.
            offline -> "No internet. Connect, then tap $retryLabel again."
            notFound != null ->
                "Can't find ${ellipsize(notFound, MAX_MESSAGE - "Can't find . Check requirements.txt.".length)}. Check requirements.txt."
            cause != null -> failed + fitCause(cause, MAX_MESSAGE - failed.length)
            // Not "Dependency install failed: ", which leaves pip's line only 31 characters.
            detail != null -> failed + ellipsize(detail, MAX_MESSAGE - failed.length)
            else -> "Dependency install failed (exit $exitCode)."
        }
    }
}
