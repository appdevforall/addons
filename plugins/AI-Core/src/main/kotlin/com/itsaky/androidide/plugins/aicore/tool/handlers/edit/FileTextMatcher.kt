package com.itsaky.androidide.plugins.aicore.tool.handlers.edit

/**
 * Locates the model's snippet literally, never by regex: a model-supplied pattern would throw on an
 * unbalanced bracket and can backtrack catastrophically in-process. A miss is retried in the file's
 * own line-ending convention, then by whole lines with their indentation set aside, adapting the
 * snippet and never the file's other lines.
 */
object FileTextMatcher {

    private const val CRLF = "\r\n"
    private const val LF = "\n"

    /** Outcome of [match]. */
    sealed interface Match {
        /**
         * The snippet was found.
         * @property oldString the snippet as it actually appears in the text — the original, or
         *   its line-ending-adapted form. Callers must replace with *this*, not their input.
         * @property newString the replacement, adapted the same way, so an edit cannot leave
         *   mixed line endings behind.
         * @property occurrences how many non-overlapping times [oldString] appears.
         * @property lineEndingsAdapted whether adaptation was needed (for tracing).
         */
        data class Found(
            val oldString: String,
            val newString: String,
            val occurrences: Int,
            val lineEndingsAdapted: Boolean,
        ) : Match

        /** The snippet is absent, in any line-ending convention. */
        object NotFound : Match
    }

    /**
     * Finds [oldString] in [text], retrying in the text's line-ending convention if needed.
     * @param text the file contents (an editor buffer or the on-disk copy).
     * @param oldString the snippet the model wants replaced.
     * @param newString what to put in its place (may be empty — a deletion).
     * @return the match, with both snippets in the text's own convention.
     */
    fun match(text: String, oldString: String, newString: String): Match {
        val direct = countOccurrences(text, oldString)
        if (direct > 0) {
            return Match.Found(oldString, newString, direct, lineEndingsAdapted = false)
        }
        // Single-line snippets have no line ending or relative indentation to get wrong, so there
        // is nothing to retry.
        if (!oldString.contains(LF)) return Match.NotFound

        val adaptedOld = adaptTo(text, oldString)
        val occurrences = adaptedOld?.let { countOccurrences(text, it) } ?: 0
        if (adaptedOld != null && occurrences > 0) {
            return Match.Found(adaptedOld, adaptTo(text, newString) ?: newString, occurrences, true)
        }
        return matchLines(text, oldString, newString) ?: Match.NotFound
    }

    /**
     * Finds the one run of whole lines in [text] that equals [oldString]'s lines once each line's
     * leading and trailing whitespace is set aside. A model copying a method out of a class drops
     * the indentation the class gave it, which no literal search finds.
     *
     * @return the match, as the file's own text for those lines and [newString] moved to their
     *   indentation; null when no run or more than one matches, since choosing among several
     *   would be a guess.
     */
    private fun matchLines(text: String, oldString: String, newString: String): Match.Found? {
        val wanted = oldString.lines().map { it.trim() }.dropWhile { it.isEmpty() }.dropLastWhile { it.isEmpty() }
        // Lines compared without their ends would match across mixed endings, where which ending
        // the replacement takes is a guess.
        if (wanted.isEmpty() || hasMixedEndings(text)) return null
        val lines = text.split(LF)
        val start = (0..lines.size - wanted.size)
            .filter { at -> wanted.indices.all { lines[at + it].trim() == wanted[it] } }
            .singleOrNull() ?: return null
        val last = start + wanted.size - 1
        val from = lines.take(start).sumOf { it.length + 1 }
        val lastLineStart = from + lines.subList(start, last).sumOf { it.length + 1 }
        // A snippet that ended its last line takes that line's ending with it, so a deletion
        // leaves no empty line behind.
        val to = if (oldString.endsWith(LF) && last < lines.lastIndex) {
            lastLineStart + lines[last].length + 1
        } else {
            lastLineStart + lines[last].trimEnd('\r').length
        }
        val fileIndent = lines[start].takeWhile { it == ' ' || it == '\t' }
        val snippetIndent = oldString.lines().first { it.isNotBlank() }.takeWhile { it == ' ' || it == '\t' }
        return Match.Found(
            text.substring(from, to),
            reindent(adaptTo(text, newString) ?: newString, snippetIndent, fileIndent),
            occurrences = 1,
            lineEndingsAdapted = false,
        )
    }

    /** Moves every non-blank line of [snippet] from indentation [from] to [to], when one extends the other. */
    private fun reindent(snippet: String, from: String, to: String): String = when {
        to.startsWith(from) -> to.removePrefix(from).let { more ->
            snippet.split(LF).joinToString(LF) { if (it.isBlank()) it else more + it }
        }
        from.startsWith(to) -> from.removePrefix(to).let { less ->
            snippet.split(LF).joinToString(LF) { it.removePrefix(less) }
        }
        else -> snippet
    }

    /**
     * Rewrites [snippet]'s line endings to the convention [text] uses.
     * @param text the file contents, whose convention wins.
     * @param snippet the snippet to convert.
     * @return the converted snippet, or null when [text]'s convention is already the snippet's
     *   (nothing to try) or is mixed (no single convention to convert to).
     */
    private fun adaptTo(text: String, snippet: String): String? {
        val textHasCrlf = text.contains(CRLF)
        return when {
            textHasCrlf && !hasMixedEndings(text) && !snippet.contains('\r') -> toCrlf(snippet)
            !textHasCrlf && snippet.contains(CRLF) -> snippet.replace(CRLF, LF)
            else -> null
        }
    }

    /** A lone LF outside a CRLF pair means mixed endings, where either conversion is a guess. */
    private fun hasMixedEndings(text: String): Boolean =
        text.contains(CRLF) && text.replace(CRLF, "").contains(LF)

    private fun toCrlf(snippet: String): String = snippet.replace(CRLF, LF).replace(LF, CRLF)

    /**
     * Non-overlapping occurrence count of [needle] in [haystack].
     * @param haystack the text to search.
     * @param needle the text to look for.
     * @return how many times the snippet appears; 0 for an empty needle.
     */
    fun countOccurrences(haystack: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var index = haystack.indexOf(needle)
        while (index >= 0) {
            count++
            index = haystack.indexOf(needle, index + needle.length)
        }
        return count
    }
}
