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
        // Dropped packets: "Connection to pypi.org timed out. (connect timeout=15)".
        "ConnectTimeoutError",
        // A Wi-Fi sign-in page answers in place of the server.
        "SSLError",
        "Name or service not known",
        "ProxyError",
        // A download that stopped partway: pip's own error once its resumes ran out, and urllib3's for a reset.
        "incomplete-download",
        "Connection broken:",
        // apt's wording for a failed lookup.
        "Could not resolve",
        "Something wicked happened resolving",
    )

    /** In pip's "WARNING: Retrying (Retry(total=0, ...)) after connection broken by ..." line, logged before its last try. */
    private const val LAST_RETRY = "Retry(total=0,"

    /** The versions pip found of a requirement it couldn't satisfy, from the index page and the wheel folder; "none" for none. */
    private val FROM_VERSIONS = Regex("\\(from versions: ([^)]*)\\)")

    private fun isOffline(text: String): Boolean = OFFLINE_SIGNS.any { text.contains(it, ignoreCase = true) }

    /** A requirement's project name as pip puts it in an index URL: lower case, each run of `-`, `_` or `.` as `-`. */
    private fun indexName(requirement: String): String =
        Regex("^[A-Za-z0-9][A-Za-z0-9._-]*").find(requirement)?.value.orEmpty().lowercase().replace(Regex("[-_.]+"), "-")

    /** pip's [text] lists no version of [requirement], or only ones from the files in [bundled]: no index page loaded. */
    private fun foundOnlyBundled(text: String, requirement: String, bundled: List<String>): Boolean =
        FROM_VERSIONS.find(text)?.groupValues?.get(1)?.split(", ")?.all { version ->
            version == "none" || bundled.any { indexName(it).startsWith(indexName("${indexName(requirement)}-$version") + "-") }
        } == true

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

    /** The cases where the project's files say for sure what is wrong. Anything else gets [genericMessage]. */
    sealed class Resolution {
        /** The whole dotted path exists in the project folder ([path] is a file, or a package folder ending in `/`). */
        class Own(val path: String) : Resolution()

        /** The packages exist in the project folder, but [path] (the next part) doesn't, and nothing else shares the top name. */
        class MissingPart(val path: String) : Resolution()

        /**
         * As [MissingPart], but the next part is there with its name in another case: [name] is that file, or that
         * folder ending in `/`. Python matches names exactly.
         */
        class Case(val name: String) : Resolution()
    }

    /**
     * Walks the dotted [module] from the project folder through regular packages (folders with `__init__.py`). Returns
     * null when unsure: the top name isn't in the project folder, a folder has no `__init__.py` (namespace packages can
     * merge with other folders), a part is a `.py` file, or a part is missing while the top name also exists elsewhere
     * (for example under `src/`, which a pytest `pythonpath` setting can put first). Names must match exactly, as
     * Python's do, so they are looked up in the folder's listing: Android's shared storage finds `Utils.py` when only
     * `utils.py` exists.
     */
    fun resolve(root: File, module: String, maxEntries: Int = MAX_ENTRIES): Resolution? {
        val parts = module.split('.')
        var dir = root
        var rel = ""
        for ((i, part) in parts.withIndex()) {
            val folder = File(dir, part)
            val names = dir.list()?.toSet().orEmpty()
            val isPackage = part in names && isRegularPackage(folder)
            val last = i == parts.lastIndex
            when {
                // A package wins over a module of the same name, as in Python.
                isPackage && last -> return Resolution.Own("$rel$part/")
                last && "$part.py" in names && File(dir, "$part.py").isFile -> return Resolution.Own("$rel$part.py")
                isPackage -> {
                    dir = folder
                    rel = "$rel$part/"
                }
                i > 0 && part !in names && "$part.py" !in names &&
                    locations(root, parts.first(), maxEntries).let { !it.incomplete && it.matches == listOf(File(root, parts.first())) } ->
                    return when (val variant = caseVariant(dir, part)) {
                        // A near name that isn't a module Python could use (CART.PY, a folder with no Python files): the
                        // student would be told to make a file the storage already treats as that one, so unsure.
                        null -> if (names.any { it.equals(part, ignoreCase = true) || it.equals("$part.py", ignoreCase = true) }) {
                            null
                        } else {
                            Resolution.MissingPart("$rel$part.py")
                        }
                        // A module can't hold a submodule: unsure, as when the part is a .py file with its exact name.
                        else -> if (!last && !variant.endsWith("/")) null else Resolution.Case(variant)
                    }
                else -> return null
            }
        }
        return null
    }

    /** [dir] holds `__init__.py` spelled exactly, as Python needs; Android's shared storage also finds `__INIT__.py`. */
    private fun isRegularPackage(dir: File): Boolean =
        dir.list()?.contains("__init__.py") == true && File(dir, "__init__.py").isFile

    /**
     * [dir] is a folder Python could import: a regular package or, outside the skipped folders, one that holds a `.py`
     * file or a regular package (a namespace package).
     */
    private fun holdsPython(dir: File): Boolean =
        isRegularPackage(dir) || !skipped(dir) && dir.list()?.let { entries ->
            // A .py file by its name first; then a subpackage, among a few folders only, so a data folder of
            // thousands of entries costs one listing.
            entries.any { it.endsWith(".py") && File(dir, it).isFile } ||
                entries.sorted().asSequence().filter { '.' !in it }.take(MAX_SUBPACKAGE_CHECKS).any { isRegularPackage(File(dir, it)) }
        } == true

    /**
     * [child] is a `.py` file or a folder Python could import whose name is [name] in another case. A `.PY` ending
     * doesn't count: Python looks for `.py` exactly.
     */
    private fun isCaseVariant(child: File, name: String, isDir: Boolean): Boolean =
        if (isDir) {
            child.name != name && child.name.equals(name, ignoreCase = true) && holdsPython(child)
        } else {
            child.name.endsWith(".py") && child.name != "$name.py" &&
                child.name.dropLast(".py".length).equals(name, ignoreCase = true) && child.isFile
        }

    /** The child of [dir] that is [part] in another case, a folder before a file as Python looks; a folder ends in `/`. */
    private fun caseVariant(dir: File, part: String): String? {
        // Names first, so only the few that match cost a look at the file itself.
        val candidates = dir.listFiles { _, name -> name.equals(part, ignoreCase = true) || name.equals("$part.py", ignoreCase = true) }
            ?.sortedBy { it.name }.orEmpty()
        candidates.firstOrNull { it.isDirectory && isCaseVariant(it, part, isDir = true) }?.let { return it.name + "/" }
        return candidates.firstOrNull { !it.isDirectory && isCaseVariant(it, part, isDir = false) }?.name
    }

    /** Folders pytest and Python tooling never hold the student's own modules in; a venv holds every installed package. */
    private val SKIPPED_DIRS = setOf("venv", ".venv", "build", "dist", "node_modules", "__pycache__", "site-packages", "CVS")

    private fun skipped(dir: File): Boolean =
        dir.name in SKIPPED_DIRS || dir.name.startsWith(".") || dir.name.endsWith(".egg") || File(dir, "pyvenv.cfg").exists()

    /**
     * What [locations] found. [incomplete] means part of the project wasn't searched (the entry cap, a folder that
     * couldn't be listed, or one deeper than [MAX_DEPTH]), so [matches] and [caseMatches] may be missing some.
     * [caseMatches] are the files and folders whose name differs from the module's only in case, nearest first.
     */
    class Search(val matches: List<File>, val incomplete: Boolean, val caseMatches: List<File> = emptyList())

    /**
     * Every `<name>.py` file and `<name>` folder holding Python at any depth (a data folder doesn't) in the
     * project, at most [MAX_DEPTH] levels down, outside virtual environments and build folders. Symlinked
     * folders are not entered, so a link to an ancestor can't loop. After [maxEntries] entries are visited the walk
     * stops. The result is marked [Search.incomplete] when the walk stopped, or a folder it would enter couldn't be
     * listed, was too deep, or was a link.
     *
     * The same walk collects [Search.caseMatches], in the project folder only: each `.py` file or folder Python could
     * import whose name is [name] in another case (see [isCaseVariant]), by name. Names come from the folder's listing,
     * as Python reads them: Android's shared storage would also find `Utils.py` by asking for it when only `utils.py`
     * exists. The project folder is listed first, so the cap cuts them short only in a folder of more entries than it.
     */
    fun locations(root: File, name: String, maxEntries: Int = MAX_ENTRIES): Search {
        val found = mutableListOf<File>()
        val caseFound = mutableListOf<File>()
        var visited = 0
        var incomplete = false
        // Each folder to list, its depth, and the folders with the module's name it is in.
        val pending = ArrayDeque<Triple<File, Int, List<File>>>()
        pending.addLast(Triple(root, 0, emptyList()))
        fun result(stopped: Boolean) =
            Search(found, stopped, caseFound.sortedBy { it.name })
        while (pending.isNotEmpty()) {
            val (dir, depth, named) = pending.removeLast()
            // null when the folder can't be read, which isn't the same as an empty one.
            val listed = dir.listFiles()
            if (listed == null) {
                incomplete = true
                continue
            }
            for (child in listed.sortedBy { it.name }) {
                if (++visited > maxEntries) return result(stopped = true)
                val isDir = child.isDirectory
                // A skipped folder matches only as a regular package: build/ holding output isn't the student's code, but
                // build/ with an __init__.py is, and resolve() needs it found to say which part is missing.
                if (child.name == "$name.py" && child.isFile || child.name == name && isDir && holdsPython(child)) {
                    found += child
                } else if (depth == 0 && isCaseVariant(child, name, isDir)) {
                    caseFound += child
                }
                // A .py file at any depth makes a folder with the name the student's: shop/ holding only cart/views/home.py.
                if (child.name.endsWith(".py") && child.isFile) found += named.filter { it !in found }
                if (isDir && !skipped(child)) {
                    // A linked folder isn't entered (a link to an ancestor would loop), so it wasn't searched either.
                    val link = java.nio.file.Files.isSymbolicLink(child.toPath())
                    if (!link && depth + 1 < MAX_DEPTH) pending.addLast(Triple(child, depth + 1, if (child.name == name) named + child else named)) else incomplete = true
                }
            }
        }
        return result(incomplete)
    }

    private const val MAX_DEPTH = 12

    /** Folders in a folder with the name looked into for a subpackage; a folder with more is judged by its first ones by name. */
    private const val MAX_SUBPACKAGE_CHECKS = 50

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

    /**
     * When no `.py` file or folder holding Python in the project has the module's name and installing requirements.txt can't help: there is
     * none, or its install didn't provide the module. Both causes are named, because a module the student renamed
     * looks the same as a package missing from requirements.txt, and a line in requirements.txt for the student's own
     * module would fetch an unrelated package of that name.
     */
    fun genericMessage(module: String): String =
        "Missing ${ellipsize(module, MAX_MESSAGE - "Missing . Check its name or requirements.txt.".length)}. Check its name or requirements.txt."

    /**
     * The modules the Starter and Flask templates import: their tests do `from main import greet` and
     * `from app import app`, and the Flask `app.py` does `app.config.from_object("config")` when it loads. When the
     * project has no such file, the student renamed or moved it: pip can't bring it back, and a line for it in
     * requirements.txt would fetch an unrelated package of that name.
     */
    val TEMPLATE_MODULES = setOf("main", "app", "config")

    /** When a module in [TEMPLATE_MODULES] is missing; short names, so it fits. requirements.txt isn't mentioned. */
    fun templateFileMessage(module: String): String = "Can't find $module.py. Check the file name."

    /**
     * When a `.py` file or a folder holding Python elsewhere in the project has the module's top name: under `src/`, in
     * another test folder, or a namespace folder. Which one is meant can't be told.
     */
    fun elsewhereMessage(module: String): String =
        "Can't import ${ellipsize(module, MAX_MESSAGE - "Can't import . Check its name and folder.".length)}. Check its name and folder."

    /**
     * When the project has a file or folder whose name differs from the module's, or from one of its parts, only in
     * case ([name], a folder's ending in `/`). Python matches names exactly; the student sees the file and can't tell
     * why the import fails.
     */
    fun caseMessage(module: String, name: String): String {
        val budget = MAX_MESSAGE - "Can't import . Match the case of .".length
        // The name is what to rename or retype, so it gets its room first; the module keeps at least a third.
        val n = ellipsize(name, minOf(name.length, budget - minOf(module.length, budget / 3)))
        return "Can't import ${ellipsize(module, budget - n.length)}. Match the case of $n."
    }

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

    /** What a tracked key holds. */
    enum class Kind { INSTALLING, INSTALLED, TRIED }

    /**
     * How a recovery install ended, to be kept for its requirements.txt: [INSTALLED] when the module was found after
     * it, [TRIED] when pip succeeded but the module wasn't found or couldn't be confirmed (the check couldn't tell, or
     * the name is dotted). Null when the install failed, was cancelled or refused: the next tap may try again.
     */
    enum class Outcome { INSTALLED, TRIED }

    /**
     * One key's state as of one requirements.txt [stamp]. Records are compared by identity, so a finish or a release
     * changes only the record it was handed, never a newer one.
     */
    class Record internal constructor(internal val kind: Kind, internal val stamp: String)

    /** What a tap on a test failure should do for one module, tracked so one install runs per module and requirements.txt content. */
    sealed class Claim {
        /** This tap holds the key: it installs, then ends the claim with [InstallTracker.finish]. */
        class Claimed internal constructor(internal val record: Record) : Claim()

        /** Another tap's install for this module is running. */
        object Installing : Claim()

        /** pip installed this requirements.txt and the module was found then; [InstallTracker.release] drops just this record. */
        class Installed internal constructor(internal val record: Record) : Claim()

        /** pip installed this requirements.txt but the module wasn't found or couldn't be confirmed. */
        object Tried : Claim()
    }

    /**
     * One record per "project:module" key: installing, installed, or tried, as of one requirements.txt stamp. A key is
     * claimed with one atomic put; a record for older content is replaced unless its install is still running. So no
     * second install starts, pip runs once per module and requirements.txt content, and no tap is told the wrong thing.
     */
    class InstallTracker {
        private val records = java.util.concurrent.ConcurrentHashMap<String, Record>()

        fun claim(key: String, stamp: String): Claim {
            val mine = Record(Kind.INSTALLING, stamp)
            while (true) {
                val prev = records.putIfAbsent(key, mine) ?: return Claim.Claimed(mine)
                when {
                    prev.kind == Kind.INSTALLING -> return Claim.Installing
                    // requirements.txt changed since; if another tap replaced the record first, look again.
                    prev.stamp != stamp -> if (records.replace(key, prev, mine)) return Claim.Claimed(mine)
                    prev.kind == Kind.INSTALLED -> return Claim.Installed(prev)
                    else -> return Claim.Tried
                }
            }
        }

        /** Ends [claim]: [outcome] is kept until requirements.txt changes; null releases the key for a retry. */
        fun finish(key: String, claim: Claim.Claimed, outcome: Outcome?) {
            val mine = claim.record
            when (outcome) {
                null -> records.remove(key, mine)
                Outcome.INSTALLED -> records.replace(key, mine, Record(Kind.INSTALLED, mine.stamp))
                Outcome.TRIED -> records.replace(key, mine, Record(Kind.TRIED, mine.stamp))
            }
        }

        /** Drops the installed record a recheck found, unless the key holds a newer one by now. */
        fun release(key: String, installed: Claim.Installed) {
            records.remove(key, installed.record)
        }
    }

    /**
     * A content hash of requirements.txt, so an edit that keeps the size and time still counts; empty when there is
     * none, or it can't be read (deleted after the check, say): this runs in coroutines that must not throw.
     */
    fun requirementsStamp(file: File): String =
        runCatching {
            java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        }.getOrDefault("")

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
     * that say why requirements conflict to [stdout]; only those are read from [stdout]. [bundled] holds the file names
     * in the wheel folder pip was given: it lists their versions even when it is offline.
     */
    fun installFailureMessage(
        exitCode: Int,
        error: String?,
        stderr: String,
        retryLabel: String,
        stdout: String = "",
        bundled: List<String> = emptyList(),
    ): String {
        val text = (error.orEmpty() + "\n" + stderr)
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // pip can end a failure with note: and hint: lines that only point back; its ERROR: or error: line says what failed.
        val detail = (lines.lastOrNull { it.startsWith("ERROR:") && PIP_POINTERS.none { p -> it.contains(p) } }
            ?: lines.lastOrNull { it.startsWith("error:") }
            ?: lines.lastOrNull { line -> PIP_ASIDES.none { line.startsWith(it) } })
            ?.let(::withoutErrorPrefix)
            // Above a traceback, whose last line says what failed.
            ?.let { if (it == "Exception:") lines.last() else it }
            ?.removeSuffix(CONFLICT_REASON)
        val notFound = NO_DISTRIBUTION.find(text)?.groupValues?.get(1)
        // pip retries a broken connection (5 times by default) with a WARNING each time, "total=0" before the last try.
        // A retry that then worked isn't being offline, so it counts only for the index page of the requirement pip
        // then couldn't find, and only if pip found no versions but the bundled ones: when the last try loads the page, pip
        // lists the page's too ("from versions: 1.16.0, 1.17.0"). A network error in the host's error or in the line that
        // says what failed counts too.
        val offline = isOffline(error.orEmpty()) || detail?.let(::isOffline) == true ||
            notFound != null && foundOnlyBundled(text, notFound, bundled) &&
            lines.any { it.contains(LAST_RETRY) && isOffline(it) && it.endsWith("/${indexName(notFound)}/") }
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
