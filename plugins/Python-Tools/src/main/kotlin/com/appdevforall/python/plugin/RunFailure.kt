package com.appdevforall.python.plugin

/**
 * Reads a Terminal run's output to tell whether the program stopped because a package is missing.
 *
 * Only the traceback the program stopped with counts, and only when the output ends with it: the last traceback, with
 * the ones Python chained before it ("During handling of the above exception..." or "The above exception was the
 * direct cause..."), so Django's manage.py, which turns the missing module into its own ImportError, still counts.
 * A traceback Python prints while shutting down or for another thread ("Exception ignored ...", "Error in atexit...",
 * "Exception in thread") right after the one the program stopped with is read together with it. A missing module the
 * program caught and printed doesn't count when the program printed anything after it, or failed another way. Python
 * flushes the program's output before it prints the traceback, so text printed without a newline comes first, on the
 * traceback's first line ("Loading...Traceback (most recent call last):"), as seen on a phone.
 *
 * Limits: a program that prints a caught traceback (traceback.print_exc(), logging.exception) and then exits non-zero
 * without printing anything more looks the same as one that stopped on it, and starts an install. A missing module
 * followed by lines Python itself prints after a traceback, such as a warning at shutdown or an exception note, doesn't.
 */
internal object RunFailure {
    private const val TRACEBACK = "Traceback (most recent call last):"
    private val CHAIN_LINKS = setOf(
        "During handling of the above exception, another exception occurred:",
        "The above exception was the direct cause of the following exception:",
    )

    /**
     * Whether [line] is what Python prints right before a traceback it reports while shutting down, or from another
     * thread. Every "Exception ignored" report has a colon: up to 3.12 after the message ("Exception ignored in:
     * <function C.__del__ at 0x...>", "Exception ignored in atexit callback: <function f at 0x...>", "Exception ignored
     * on calling ctypes callback function: <...>"), from 3.13 at the end ("Exception ignored while calling deallocator
     * <function C.__del__ at 0x...>:"). A thread's is "Exception in thread Thread-1 (worker):" in each, and up to 3.10
     * an atexit one is "Error in atexit._run_exitfuncs:". A line the program printed, such as "Exception ignored, using
     * defaults", isn't one.
     */
    private fun isReportIntro(line: String): Boolean =
        line.startsWith("Exception ignored ") && ':' in line || line == "Error in atexit._run_exitfuncs:" ||
            line.startsWith("Exception in thread ") && line.endsWith(":")

    // Python 3.11+ frames an exception group's tracebacks with one margin on each line, indented at least two spaces:
    // "  + Exception Group Traceback ...", "  | ...", rules such as "  +-+---------------- 1 ----------------" (or
    // "... ---" when it cuts the list) and "    | and 85 more exceptions".
    // A group's header, also after text printed without a newline ("Loading...  + Exception Group Traceback ...").
    private val GROUP_HEADER = Regex("""\s{2}\+ Exception Group Traceback \(most recent call last\):$""")
    private val GROUP_RULE = Regex("""^\s{2,}\+[-+\d. ]*$""")
    private val GROUP_PREFIX = Regex("""^\s{2,}[|+] ?""")

    // What a group's rules become: not an exception line, and, like a frame, something an exception line may follow.
    private const val RULE = "  +"

    // Python 3's message for a name missing from an importable module; group 1 is the module.
    private val CANNOT_IMPORT_NAME = Regex("""cannot import name '[^']+' from '([^']+)'""")

    /**
     * The exception lines of the traceback chain [output] ends with: the lines that aren't indented (a group's "and 85
     * more exceptions" among them), without the traceback headers, chain links and report intros. Empty when the
     * output doesn't end with a traceback.
     */
    fun finalExceptionLines(output: String): List<String> {
        val raw = output.lines().map { it.trimEnd() }
        // Only lines from the first group on are unframed, so the program's own earlier output stays as it was.
        val firstGroup = raw.indexOfFirst { GROUP_HEADER.containsMatchIn(it) }
        val lines = if (firstGroup < 0) raw else raw.mapIndexed { i, line -> if (i >= firstGroup) unframe(line) else line }
        // A header may follow text the program printed without a newline, such as "Loading...", but a frame line
        // always comes next. One inside an exception group ("  | Traceback ...") belongs to the group, which is read
        // from its own header.
        fun isHeader(i: Int): Boolean {
            if (!raw[i].endsWith(TRACEBACK) || firstGroup in 0..i && raw[i].trimStart().startsWith("|")) return false
            val next = (i + 1 until lines.size).firstOrNull { lines[it].isNotBlank() } ?: return false
            return lines[next].trimStart().startsWith("File ")
        }
        // An exception line right after frames, as a traceback ends; a program's own output follows other output.
        fun endsTraceback(i: Int): Boolean {
            if (lines[i].isBlank() || lines[i][0].isWhitespace() || lines[i] == RULE) return false
            val before = (i - 1 downTo 0).firstOrNull { lines[it].isNotBlank() } ?: return false
            return lines[before][0].isWhitespace()
        }
        var start = raw.indices.lastOrNull(::isHeader) ?: return emptyList()
        while (true) {
            val link = (start - 1 downTo 0).firstOrNull { lines[it].isNotBlank() } ?: break
            val joined = when {
                lines[link] in CHAIN_LINKS -> true
                // A report joins only a traceback that ends right before it (a group's closing rule aside), not one the
                // program printed earlier.
                isReportIntro(lines[link]) ->
                    (link - 1 downTo 0).firstOrNull { lines[it].isNotBlank() && lines[it] != RULE }?.let(::endsTraceback) == true
                else -> false
            }
            if (!joined) break
            start = (link - 1 downTo 0).firstOrNull(::isHeader) ?: break
        }
        // The output must end with an exception line right after the frames (a group's closing rules aside): anything
        // the program printed after a caught traceback is a line that follows another unindented line.
        val last = (lines.lastIndex downTo start).firstOrNull { lines[it].isNotBlank() && lines[it] != RULE } ?: return emptyList()
        if (!endsTraceback(last)) return emptyList()
        return lines.drop(start).filter { line ->
            line.isNotBlank() && !line[0].isWhitespace() && !line.endsWith(TRACEBACK) && line !in CHAIN_LINKS &&
                !isReportIntro(line)
        }
    }

    /** [line] without its exception group margin (one per line); a rule becomes [RULE]. */
    private fun unframe(line: String): String = if (GROUP_RULE.matches(line)) RULE else GROUP_PREFIX.replaceFirst(line, "")

    /**
     * True when the program in [output] stopped on a missing module, or on "cannot import name 'X' from 'pkg'" for a
     * pkg that [requirements] (requirements.txt's lines, read only when needed; null when there is none) lists:
     * installing may bring the version of pkg that has X. Any other such ImportError, for example from the student's
     * own module, is a code error that an install cannot fix.
     */
    fun isMissingDependency(output: String, requirements: () -> List<String>?): Boolean {
        val lines = finalExceptionLines(output)
        if (lines.any { "ModuleNotFoundError" in it || "No module named" in it }) return true
        val modules = lines.flatMap { line -> CANNOT_IMPORT_NAME.findAll(line).map { it.groupValues[1] } }
            .map { normalizePackageName(it.substringBefore('.')) }
            .toSet()
        if (modules.isEmpty()) return false
        val listed = requirements() ?: return false
        return listed.any { line ->
            val requirement = line.substringBefore('#').trim()
            // Lines such as "-r other.txt" and "--find-links" are options, not packages.
            !requirement.startsWith("-") &&
                normalizePackageName(requirement.takeWhile { it.isLetterOrDigit() || it in "-_." }) in modules
        }
    }

    // pip treats case, "-" and "_" in a package name as the same.
    private fun normalizePackageName(name: String): String = name.lowercase().replace('-', '_')
}
