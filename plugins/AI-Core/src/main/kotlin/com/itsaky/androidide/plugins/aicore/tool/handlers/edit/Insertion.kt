package com.itsaky.androidide.plugins.aicore.tool.handlers.edit

/**
 * Decides where text goes when a model asks to add it to a file without saying where.
 *
 * A small model asked to "add a method" sends the method and an empty `old_string`; made to name
 * the line to put it beside, it picks one inside another method, or repeats half the file. So the
 * place is chosen here, by the file's shape: inside the type or XML root element the file ends
 * with, as that block's last entry, otherwise at the end of the file.
 *
 * Pure and thread-safe.
 */
internal object Insertion {

    /**
     * An insertion expressed as an ordinary edit.
     *
     * @property oldString text the file holds exactly once: its last lines, as many as that takes.
     * @property newString that text with the addition placed in it.
     * @property where where the addition went, to tell the model and the user.
     */
    data class Placed(val oldString: String, val newString: String, val where: String)

    private const val DEFAULT_INDENT = "    "

    /** `enum class` names the type after `class`, so a bare `enum` is Java's. */
    private val TYPE_HEADER = Regex("""\b(class|interface|object|record|enum(?!\s+class))\s+(\w+)""")

    private val XML_ROOT_END = Regex("""</[\w.:-]+>\s*""")

    /** Lines that sit at column 0 above a block's body without being its header. */
    private val NOT_A_HEADER = listOf("}", ")", "//", "/*", "*", "@")

    /**
     * Places [addition] in [original].
     *
     * @param original the file's text; not empty.
     * @param addition the text to add, its lines separated by `\n`.
     * @return the edit that adds it.
     */
    fun place(original: String, addition: String): Placed {
        val eol = if ("\r\n" in original) "\r\n" else "\n"
        val lines = original.split(eol)
        val last = lines.indexOfLast { it.isNotBlank() }
        val closer = lines.getOrNull(last).orEmpty()
        val where = when {
            closer == "}" -> TYPE_HEADER.find(headerAbove(lines, last))?.let {
                "in ${it.groupValues[1]} ${it.groupValues[2]}, before its closing brace"
            }
            XML_ROOT_END.matches(closer) -> "before ${closer.trim()}"
            else -> null
        }
        val body = addition.trim('\n', '\r').split("\n").map { it.trimEnd('\r') }

        if (where == null) {
            val tail = uniqueTail(original, lines, eol, from = maxOf(last, 0))
            val gap = when {
                tail.endsWith(eol) -> ""
                else -> eol
            }
            // A blank line sets a new top-level declaration apart from a block; a list of settings has none.
            val spacer = if (closer == "}") eol else ""
            return Placed(tail, tail + gap + spacer + body.joinToString(eol) + eol, "at the end of the file")
        }

        val indent = if (body.first { it.isNotBlank() }.first().isWhitespace()) "" else memberIndent(lines)
        val member = body.joinToString(eol) { if (it.isBlank()) "" else indent + it } + eol
        val previous = lines.take(last).lastOrNull { it.isNotBlank() }.orEmpty().trimEnd()
        val spacer = if (closer == "}" && lines[last - 1].isNotBlank() && !previous.endsWith("{")) eol else ""
        val tail = uniqueTail(original, lines, eol, from = last)
        val closing = lines.drop(last).joinToString(eol)
        return Placed(tail, tail.removeSuffix(closing) + spacer + member + closing, where)
    }

    /**
     * Whether [original] already has [addition], however each is indented: the same addition sent
     * twice would otherwise put a method in a class twice.
     *
     * @param original the file's text.
     * @param addition the text asked to be added.
     * @return true when every line of [addition] is in [original], in order and together.
     */
    fun holds(original: String, addition: String): Boolean {
        fun flat(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        return flat(addition).isNotEmpty() && flat(original).contains(flat(addition))
    }

    /** The first line above [closing] that starts a top-level declaration, or "" when there is none. */
    private fun headerAbove(lines: List<String>, closing: Int): String =
        lines.take(closing).lastOrNull { line ->
            line.isNotBlank() && !line.first().isWhitespace() && NOT_A_HEADER.none(line::startsWith)
        }.orEmpty()

    /** What the file indents a block's entries by: its first indented line's indentation. */
    private fun memberIndent(lines: List<String>): String =
        lines.firstOrNull { it.isNotBlank() && it.first().isWhitespace() }
            ?.takeWhile { it.isWhitespace() } ?: DEFAULT_INDENT

    /** The file's text from line [from] on, started earlier a line at a time until it occurs once. */
    private fun uniqueTail(original: String, lines: List<String>, eol: String, from: Int): String {
        var start = from
        var tail = lines.drop(start).joinToString(eol)
        while (start > 0 && original.indexOf(tail) != original.lastIndexOf(tail)) {
            start--
            tail = lines.drop(start).joinToString(eol)
        }
        return tail
    }
}
