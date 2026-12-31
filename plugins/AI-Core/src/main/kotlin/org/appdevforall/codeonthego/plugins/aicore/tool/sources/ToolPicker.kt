package org.appdevforall.codeonthego.plugins.aicore.tool.sources

/**
 * Chooses which contributed tools a small on-device model is shown for one request.
 *
 * Its prompt has room for a few, so with more connected the best matches for the user's words are
 * picked here. The model is not asked to search for them itself: a 1.5B model did so for 4 of 10
 * requests and guessed at the rest (ADFA-7874).
 *
 * Reads the snapshot's own handlers, already listed at startup, so picking never uses the network.
 */
object ToolPicker {

    private const val NAME_SCORE = 3
    private const val INSIDE_NAME_SCORE = 2
    private const val SERVER_SCORE = 2
    private const val DESCRIPTION_SCORE = 1
    private const val MIN_INSIDE = 3
    private const val MIN_PREFIX = 4
    private const val LINE_START = "- "

    private val WHITESPACE = Regex("\\s+")
    private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")

    /** Words a request carries that say nothing about which tool it needs. */
    private val NOISE = setOf(
        "the", "an", "of", "to", "in", "on", "for", "and", "or", "my", "me", "we", "you", "it", "is", "are", "was",
        "do", "does", "did", "have", "has", "can", "with", "from", "by", "at", "this", "that", "what", "which",
        "who", "where", "when", "how", "please", "tool", "tools", "its", "not", "all", "any", "use", "using", "new",
        "now", "see", "some", "them", "then", "there", "be", "as", "if", "so",
    )

    /**
     * The best tools for [request], best first.
     *
     * Tools that match nothing fill the places left over in the order they were contributed, so a
     * request that matches none gets the first [max], as if nothing had been picked.
     *
     * @param request the user's own words, without attached files.
     * @param tools the contributed tools to choose from.
     * @param max how many to choose.
     * @return at most [max] of [tools].
     */
    fun pick(request: String, tools: List<ContributedToolHandler>, max: Int): List<ContributedToolHandler> {
        val words = wordsOf(request)
        val asked = namesIn(request)
        return tools.map { Candidate(it, it.toolName in asked, score(it, words), unmatchedNameWords(it, words)) }
            .sortedWith(
                compareByDescending<Candidate> { it.named }
                    .thenByDescending { it.score }
                    // Among equals, the name that says least else, so `get_page` is not lost behind longer
                    // names that contain it. Only among matches: the rest keep their order.
                    .thenBy { if (it.score > 0) it.unmatched else 0 }
            )
            .take(max)
            .map { it.tool }
    }

    /** Whether [request] names one of [tools] or shares a word with one, so that [pick] has a reason to choose. */
    fun matches(request: String, tools: List<ContributedToolHandler>): Boolean {
        val words = wordsOf(request)
        val asked = namesIn(request)
        return tools.any { it.toolName in asked || score(it, words) > 0 }
    }

    /** One line per tool, worded as the system prompt would have. */
    fun lines(tools: List<ContributedToolHandler>): String = tools.joinToString("\n", transform = ::lineFor)

    /**
     * The tools that earlier messages of the chat described, where that text is still in it.
     *
     * The model reads it again on every later message, so it may call them; forbidden, its call would
     * be steered into a built-in with a similar name. Only a whole, unchanged line counts: a tool whose
     * line was compacted away, or that was since redefined, does not.
     *
     * @param turns the text of the user's turns, as they will be sent.
     * @param tools the contributed tools there are now.
     * @return the names of those still described.
     */
    fun describedIn(turns: List<String>, tools: List<ContributedToolHandler>): Set<String> {
        val lines = turns.flatMapTo(mutableSetOf()) { it.lines() }
        return tools.filter { lineFor(it) in lines }.mapTo(mutableSetOf()) { it.toolName }
    }

    private class Candidate(val tool: ContributedToolHandler, val named: Boolean, val score: Int, val unmatched: Int)

    /** The words of [request] a tool's name could be, without the quotes or punctuation around them. */
    private fun namesIn(request: String): Set<String> =
        request.lowercase().split(WHITESPACE).mapTo(mutableSetOf()) { word ->
            word.trim { !it.isLetterOrDigit() && it != '_' }
        }

    private fun lineFor(tool: ContributedToolHandler): String =
        "$LINE_START${tool.toolName}: ${PromptToolBudget.describe(tool).text}"

    private fun score(tool: ContributedToolHandler, words: Set<String>): Int {
        val inName = wordsOf(tool.toolName)
        val inServer = wordsOf(tool.groupLabel)
        // The part the model would read; a long description's tail matches almost anything.
        val inDescription = wordsOf(tool.description.take(PromptToolBudget.MAX_DESCRIPTION_CHARS))
        return words.sumOf { word ->
            when {
                inName.any { similar(it, word) } -> NAME_SCORE
                // `editJiraIssue` is registered as `editjiraissue`, one word that hides three.
                isInside(tool.toolName, word) -> INSIDE_NAME_SCORE
                inServer.any { similar(it, word) } -> SERVER_SCORE
                inDescription.any { similar(it, word) } -> DESCRIPTION_SCORE
                else -> 0
            }
        }
    }

    private fun unmatchedNameWords(tool: ContributedToolHandler, words: Set<String>): Int =
        wordsOf(tool.toolName).count { part -> words.none { similar(part, it) } }

    /** The length is checked without the plural `s`: "its" would otherwise be found in every `edit`. */
    private fun isInside(name: String, word: String): Boolean {
        val singular = word.removeSuffix("s")
        return singular.length >= MIN_INSIDE && name.contains(singular)
    }

    /**
     * Equal, a plural, or one starts the other, so `issues` finds `issue` and `repo` finds `repository`.
     * Three letters are too few to start with: "use" would find `user`.
     */
    private fun similar(a: String, b: String): Boolean =
        a == b || a == b + "s" || b == a + "s" ||
            (minOf(a.length, b.length) >= MIN_PREFIX && (a.startsWith(b) || b.startsWith(a)))

    private fun wordsOf(text: String): Set<String> =
        text.lowercase().split(NOT_WORD).filterTo(mutableSetOf()) { word ->
            // A lone letter says nothing, but a lone digit can be all that tells two tools apart.
            (word.length > 1 || word.singleOrNull()?.isDigit() == true) && word !in NOISE
        }
}
