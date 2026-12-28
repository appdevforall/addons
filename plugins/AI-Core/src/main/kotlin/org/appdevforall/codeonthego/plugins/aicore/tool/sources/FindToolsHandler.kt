package org.appdevforall.codeonthego.plugins.aicore.tool.sources

import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolCall
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolHandler
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolOutputBudget
import org.appdevforall.codeonthego.plugins.aicore.tool.ToolSchema

/**
 * Lets a small on-device model look up contributed tools instead of being shown them all.
 *
 * Its prompt then holds one tool and a line per MCP server, whatever number of tools they offer, and
 * the few tools a request needs arrive as this tool's result. As a result, not in the system prompt:
 * the local backend reuses its work on the unchanged start of the prompt, so changing the tool list
 * mid-run would make it read nearly everything again.
 *
 * Reads the snapshot's own handlers, already listed at startup, so a lookup never uses the network.
 *
 * @param tools the contributed tools to search; empty in the catalogue of built-ins, where this only
 *   reserves the name and checks that the prompt config describes it.
 * @param budget the per-result cap; matches that do not fit are left out whole, never cut.
 */
class FindToolsHandler(
    private val tools: List<ContributedToolHandler> = emptyList(),
    private val budget: ToolOutputBudget = ToolOutputBudget.DEFAULT,
) : ToolHandler {

    override val toolName: String = TOOL_NAME

    /** The servers and what each offers; `tool_descriptions.yml`'s wording is put before it. */
    override val description: String = if (tools.isEmpty()) "" else "Servers: ${index()}"

    override val parametersSchema: Map<String, Any> = ToolSchema.objectOf(
        ARG_QUERY to ToolSchema.string(),
        ARG_SERVER to ToolSchema.string(),
    )

    /**
     * Answers with the best matches, in the wording the prompt would have used for them.
     *
     * Finding nothing is a success with the servers listed again: reported as a failure, the run
     * would count as abandoned when the model then rightly answers in prose.
     */
    override suspend fun execute(args: Map<String, Any?>): ToolResult {
        val server = args[ARG_SERVER]?.toString().orEmpty()
        val query = args[ARG_QUERY]?.toString().orEmpty()

        val onServer = tools.filter { names(it.groupLabel, server) }
        // A server name that matches nothing is dropped, not failed on: the query may still find it.
        val candidates = onServer.ifEmpty { tools }
        val words = wordsOf(if (onServer.isEmpty()) "$query $server" else query)
        val asked = query.lowercase().split(WHITESPACE)
        val scored = candidates.map { it to score(it, words) }
            .filter { (tool, score) -> score > 0 || tool.toolName in asked }
            // A tool asked for by its name comes first; among equals, the name that says least else, so
            // `get_page` is not lost behind five longer names that contain it.
            .sortedWith(
                compareByDescending<Pair<ContributedToolHandler, Int>> { it.first.toolName in asked }
                    .thenByDescending { it.second }
                    .thenBy { (tool, _) -> wordsOf(tool.toolName).count { part -> words.none { similar(part, it) } } }
            )
            .map { it.first }
        // The model named a server but searched for words its tools do not use: show what it has.
        val matches = scored.ifEmpty { onServer }
        if (matches.isEmpty()) {
            return ToolResult.success("No tool matches. Try other words, or name a server: ${index()}")
        }

        val lines = mutableListOf<String>()
        // The closing line about what was left out has to fit too.
        var room = budget.dataChars() - MORE_ROOM
        for (tool in matches.take(MAX_MATCHES)) {
            val line = lineFor(tool)
            if (line.length + 1 > room) break
            room -= line.length + 1
            lines += line
        }
        val left = matches.size - lines.size
        if (left > 0) lines += "$left more match; use other words to narrow it down."
        return ToolResult.success(FOUND, lines.joinToString("\n"))
    }

    /**
     * One entry per server, `name (count): first tools`, capped however many servers there are.
     *
     * The tools are spelled as words, `list pulls`: the grammar does not allow their names yet, and a
     * model that started on `list_pulls` would be steered into a built-in such as `list_files`.
     */
    private fun index(): String {
        val servers = tools.groupBy { it.groupLabel }.entries.toList()
        val shown = servers.take(MAX_SERVERS).joinToString("; ") { (name, offered) ->
            val names = StringBuilder()
            for (tool in offered) {
                val topic = tool.toolName.replace('_', ' ')
                val next = if (names.isEmpty()) topic else ", $topic"
                if (names.length + next.length > MAX_SERVER_TOOL_CHARS) {
                    names.append(", …")
                    break
                }
                names.append(next)
            }
            "$name (${offered.size}): $names"
        }
        val rest = servers.size - MAX_SERVERS
        return if (rest > 0) "$shown; and $rest more" else shown
    }

    /** Whether [asked] is [label] or a recognisable part of it, ignoring case and punctuation. */
    private fun names(label: String, asked: String): Boolean {
        val wanted = asked.lowercase().filter { it.isLetterOrDigit() }
        return wanted.isNotEmpty() && label.lowercase().filter { it.isLetterOrDigit() }.contains(wanted)
    }

    private fun score(tool: ContributedToolHandler, words: Set<String>): Int {
        val inName = wordsOf(tool.toolName)
        val inServer = wordsOf(tool.groupLabel)
        val inDescription = wordsOf(tool.description)
        return words.sumOf { word ->
            when {
                inName.any { similar(it, word) } -> NAME_SCORE
                // `editJiraIssue` is registered as `editjiraissue`, one word that hides three.
                word.length >= MIN_PREFIX && tool.toolName.contains(word.removeSuffix("s")) -> INSIDE_NAME_SCORE
                inServer.any { similar(it, word) } -> SERVER_SCORE
                inDescription.any { similar(it, word) } -> DESCRIPTION_SCORE
                else -> 0
            }
        }
    }

    /** Equal, or one starts the other, so `issues` finds `issue` and `repo` finds `repository`. */
    private fun similar(a: String, b: String): Boolean =
        a == b || (minOf(a.length, b.length) >= MIN_PREFIX && (a.startsWith(b) || b.startsWith(a)))

    private fun wordsOf(text: String): Set<String> =
        text.lowercase().split(NOT_WORD).filterTo(mutableSetOf()) { word ->
            // A lone letter says nothing, but a lone digit can be all that tells two tools apart.
            (word.length > 1 || word.singleOrNull()?.isDigit() == true) && word !in NOISE
        }

    companion object {
        /** The registered name, reserved in every snapshot and offered only where tools are looked up. */
        const val TOOL_NAME = "find_tools"

        const val ARG_QUERY = "query"
        const val ARG_SERVER = "server"

        /** Tools one lookup answers with. Each can take several hundred characters of a small window. */
        const val MAX_MATCHES = 5

        /** Servers named in the prompt; the rest are counted, and a query still finds their tools. */
        const val MAX_SERVERS = 6

        /** Characters of tool names shown for one server in the prompt. */
        private const val MAX_SERVER_TOOL_CHARS = 80

        private const val LINE_START = "- "
        private const val MORE_ROOM = 80
        private const val NAME_SCORE = 3
        private const val INSIDE_NAME_SCORE = 2
        private const val SERVER_SCORE = 2
        private const val DESCRIPTION_SCORE = 1
        private const val MIN_PREFIX = 3

        // The turn after a success tells the model it may be done, which a lookup never is.
        private const val FOUND =
            "Found these tools. Nothing has been done yet: call one of them now, by its exact name."

        private val WHITESPACE = Regex("\\s+")
        private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")

        /** Words a request carries that say nothing about which tool it needs. */
        private val NOISE = setOf("the", "an", "of", "to", "in", "on", "for", "and", "my", "me", "with", "tool", "tools")

        /**
         * The tools a batch's lookups answered with, which the grammar then has to allow.
         *
         * Read from the text the model is sent, so the two cannot disagree. Every description in it
         * was flattened to one line, so provider text cannot start a line of its own.
         *
         * @param calls the calls that ran, named as registered.
         * @param results their results, positionally aligned with [calls].
         * @return the tool names, empty when the batch held no lookup.
         */
        fun foundBy(calls: List<ToolCall>, results: List<ToolResult>): Set<String> =
            calls.zip(results)
                .filter { (call, result) -> call.name == TOOL_NAME && result.success }
                .flatMap { (_, result) -> result.data.orEmpty().lines() }
                .filter { it.startsWith(LINE_START) }
                .mapTo(mutableSetOf()) { it.removePrefix(LINE_START).substringBefore(':') }

        /**
         * The tools an earlier message's lookup described, where that answer is still in the chat.
         *
         * The model reads it again on every later message, so it may call them without looking them up
         * again; forbidden, its call would be steered into a built-in with a similar name. Only a whole,
         * unchanged line counts: a tool whose answer was compacted away or since redefined does not.
         *
         * @param turns the text of the chat's turns, as they will be sent.
         * @param tools the contributed tools there are now.
         * @return the names of those still described.
         */
        fun describedIn(turns: List<String>, tools: List<ContributedToolHandler>): Set<String> {
            val lines = turns.filter { it.contains("[$TOOL_NAME] ") }.flatMapTo(mutableSetOf()) { it.lines() }
            if (lines.isEmpty()) return emptySet()
            return tools.filter { lineFor(it) in lines }.mapTo(mutableSetOf()) { it.toolName }
        }

        private fun lineFor(tool: ContributedToolHandler): String =
            "$LINE_START${tool.toolName}: ${PromptToolBudget.describe(tool).text}"
    }
}
