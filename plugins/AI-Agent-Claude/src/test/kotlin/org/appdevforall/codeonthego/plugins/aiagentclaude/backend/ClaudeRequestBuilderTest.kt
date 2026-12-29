package org.appdevforall.codeonthego.plugins.aiagentclaude.backend

import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage.Role
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.LlmConfig
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ToolDefinition
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The request shape, which is what the Messages API 400s over: turns that do not alternate, an
 * empty text block, or a parameter the model rejects.
 */
class ClaudeRequestBuilderTest {

    private fun config() = LlmConfig("claude")

    private fun roles(messages: JSONArray) =
        (0 until messages.length()).map { messages.getJSONObject(it).getString("role") }

    private fun contents(messages: JSONArray) =
        (0 until messages.length()).map { messages.getJSONObject(it).getString("content") }

    @Test
    fun givenAPlainPrompt_whenMapped_thenItIsOneUserTurnWithTheSystemPromptApart() {
        val conversation = ClaudeRequestBuilder.conversation(emptyList(), "Hi", "Be brief.")

        assertEquals("Be brief.", conversation.system)
        assertEquals(listOf("user"), roles(conversation.messages))
        assertEquals(listOf("Hi"), contents(conversation.messages))
    }

    @Test
    fun givenToolResultsAsUserTurns_whenMapped_thenConsecutiveUserTurnsAreMerged() {
        // AI Core records a native call's turn only when the model also wrote prose, so a tool
        // result routinely follows the user's own message, and the API wants roles to alternate.
        val history = listOf(
            ChatMessage(Role.USER, "Rename count"),
            ChatMessage(Role.USER, "<tool_response>read_file ok</tool_response>"),
        )
        val conversation = ClaudeRequestBuilder.conversation(history, "<tool_response>edit ok</tool_response>", null)

        assertEquals(listOf("user"), roles(conversation.messages))
        assertEquals(
            "Rename count\n\n<tool_response>read_file ok</tool_response>\n\n<tool_response>edit ok</tool_response>",
            contents(conversation.messages).single()
        )
    }

    @Test
    fun givenAToolRoleResult_whenMapped_thenItTravelsAsUserText() {
        // A tool_result block needs the assistant tool_use it answers, which history cannot carry.
        val history = listOf(
            ChatMessage(Role.USER, "List files"),
            ChatMessage(Role.ASSISTANT, "Listing."),
            ChatMessage.toolResult("toolu_1", "list_files", "app/ build.gradle.kts"),
        )
        val conversation = ClaudeRequestBuilder.conversation(history, "Thanks", null)

        assertEquals(listOf("user", "assistant", "user"), roles(conversation.messages))
        assertEquals("app/ build.gradle.kts\n\nThanks", contents(conversation.messages).last())
    }

    private val savedCall = JSONArray(
        """[{"type":"thinking","thinking":"Need the listing.","signature":"EqQB+sig/=="},""" +
            """{"type":"redacted_thinking","data":"EmwKAhgB"},""" +
            """{"type":"text","text":"Listing."},""" +
            """{"type":"tool_use","id":"toolu_1","name":"list_files","input":{"path":"app"}},""" +
            """{"type":"tool_use","id":"toolu_2","name":"respond","input":{"message":"hi"}}]"""
    )

    private val ledger = CallLedger().apply { record(savedCall) }

    private val paired = listOf(
        ChatMessage(Role.USER, "List files"),
        ChatMessage(Role.ASSISTANT, "Listing.\n\nCalling list_files with path=app."),
        ChatMessage.toolResult("toolu_1", "list_files", "app/ build.gradle.kts"),
        ChatMessage.toolResult("toolu_2", "respond", "Not run."),
    )

    @Test
    fun givenResultsTheLedgerHolds_whenMapped_thenTheSavedMessageAndToolResultsAreSentExactly() {
        val conversation = ClaudeRequestBuilder.conversation(paired, "", null, ledger::content)

        assertEquals(1, conversation.nativeHits)
        assertJson(
            """[{"role":"user","content":"List files"},""" +
                """{"role":"assistant","content":[""" +
                """{"type":"thinking","thinking":"Need the listing.","signature":"EqQB+sig/=="},""" +
                """{"type":"redacted_thinking","data":"EmwKAhgB"},""" +
                """{"type":"text","text":"Listing."},""" +
                """{"type":"tool_use","id":"toolu_1","name":"list_files","input":{"path":"app"}},""" +
                """{"type":"tool_use","id":"toolu_2","name":"respond","input":{"message":"hi"}}]},""" +
                """{"role":"user","content":[""" +
                """{"type":"tool_result","tool_use_id":"toolu_1","content":"app/ build.gradle.kts"},""" +
                """{"type":"tool_result","tool_use_id":"toolu_2","content":"Not run."}]}]""",
            conversation.messages,
        )
        assertEquals(
            "user:text assistant:thinking,redacted_thinking,text,tool_use,tool_use user:tool_result,tool_result",
            ClaudeRequestBuilder.shape(conversation.messages),
        )
    }

    @Test
    fun givenUserTextAfterPairedResults_whenMapped_thenItFollowsTheResultsInTheSameTurn() {
        val conversation = ClaudeRequestBuilder.conversation(paired, "Thanks", null, ledger::content)

        val last = conversation.messages.getJSONObject(2).getJSONArray("content")
        assertEquals(listOf("tool_result", "tool_result", "text"), (0 until last.length()).map { last.getJSONObject(it).getString("type") })
        assertEquals("Thanks", last.getJSONObject(2).getString("text"))
    }

    @Test
    fun givenAPairedTurnBeforeALaterUserTurn_whenMapped_thenItsThinkingIsLeftOut() {
        val history = paired + ChatMessage(Role.ASSISTANT, "Here they are.")
        val conversation = ClaudeRequestBuilder.conversation(history, "Next question", null, ledger::content)

        val assistant = conversation.messages.getJSONObject(1).getJSONArray("content")
        assertEquals(listOf("text", "tool_use", "tool_use"), (0 until assistant.length()).map { assistant.getJSONObject(it).getString("type") })
    }

    @Test
    fun givenAPreviousRunEndedOnResults_whenANewPromptFollows_thenOnlyTheCurrentRunsThinkingIsSent() {
        // A run that stops on MAX_ITERATIONS or a network error leaves its results last, and the
        // next prompt merges into that tool_result turn. The new run's system prompt carries a new
        // time, so the old run's thinking would fail the prefix check: a 400.
        val nextCall = JSONArray(
            """[{"type":"thinking","thinking":"Now the build.","signature":"Ex9+sig/=="},""" +
                """{"type":"tool_use","id":"toolu_3","name":"run_build","input":{}}]"""
        )
        val ledger = CallLedger().apply { record(savedCall); record(nextCall) }

        val first = ClaudeRequestBuilder.conversation(paired, "Now build it", null, ledger::content)
        assertEquals("user:text assistant:text,tool_use,tool_use user:tool_result,tool_result,text", ClaudeRequestBuilder.shape(first.messages))

        val history = paired + listOf(
            ChatMessage(Role.USER, "Now build it"),
            ChatMessage(Role.ASSISTANT, "Calling run_build."),
            ChatMessage.toolResult("toolu_3", "run_build", "BUILD SUCCESSFUL"),
        )
        val second = ClaudeRequestBuilder.conversation(history, "", null, ledger::content)
        assertEquals(
            "user:text assistant:text,tool_use,tool_use user:tool_result,tool_result,text assistant:thinking,tool_use user:tool_result",
            ClaudeRequestBuilder.shape(second.messages),
        )
    }

    @Test
    fun givenResultsTheLedgerDoesNotHold_whenMapped_thenTheyGoAsUserTextAsBefore() {
        val conversation = ClaudeRequestBuilder.conversation(paired, "", null, CallLedger()::content)

        assertEquals(0, conversation.nativeHits)
        assertEquals(1, conversation.nativeMisses)
        assertEquals(listOf("user", "assistant", "user"), roles(conversation.messages))
        assertEquals("app/ build.gradle.kts\n\nNot run.", contents(conversation.messages).last())
    }

    @Test
    fun givenOnlySomeOfTheCallsAnswered_whenMapped_thenTheWholeGroupGoesAsText() {
        // toolu_2 has no result: pairing toolu_1 alone would leave a call without one, a 400.
        val conversation = ClaudeRequestBuilder.conversation(paired.dropLast(1), "", null, ledger::content)

        assertEquals(0, conversation.nativeHits)
        assertEquals("app/ build.gradle.kts", contents(conversation.messages).last())
    }

    @Test
    fun givenAGroupWithAnIdTheLedgerLacks_whenMapped_thenTheWholeGroupGoesAsText() {
        val history = paired.dropLast(1) + ChatMessage.toolResult("toolu_9", "respond", "Not run.")
        val conversation = ClaudeRequestBuilder.conversation(history, "", null, ledger::content)

        assertEquals(0, conversation.nativeHits)
        assertEquals(1, conversation.nativeMisses)
    }

    @Test
    fun givenNoAssistantTurnBeforeTheResults_whenPaired_thenTheSavedMessageIsInsertedBeforeThem() {
        val history = listOf(paired[0], paired[2], paired[3])
        val conversation = ClaudeRequestBuilder.conversation(history, "", null, ledger::content)

        assertEquals(listOf("user", "assistant", "user"), roles(conversation.messages))
        assertEquals(1, conversation.nativeHits)
    }

    @Test
    fun givenNoLedger_whenMapped_thenResultsGoAsTextAndNoMissIsCounted() {
        val conversation = ClaudeRequestBuilder.conversation(paired, "", null)

        assertEquals(0, conversation.nativeMisses)
        assertEquals(listOf("user", "assistant", "user"), roles(conversation.messages))
    }

    @Test
    fun givenARunThatAnsweredThroughRespond_whenAFollowUpIsMapped_thenTheAnswerIsTheAssistantTurnBeforeIt() {
        // The phone's shape (ADFA-7340): two paired calls, then respond with no prose. AI Core keeps the
        // answer as the last ASSISTANT turn, so the follow-up is its own user turn, not merged into the results.
        val first = JSONArray("""[{"type":"thinking","thinking":"t","signature":"s1"},""" +
            """{"type":"tool_use","id":"toolu_a","name":"read_sql_template","input":{}}]""")
        val second = JSONArray("""[{"type":"tool_use","id":"toolu_b","name":"search_project","input":{}}]""")
        val ledger = CallLedger().apply { record(first); record(second) }
        val history = listOf(
            ChatMessage(Role.USER, "Show the SQL"),
            ChatMessage(Role.ASSISTANT, "Calling read_sql_template."),
            ChatMessage.toolResult("toolu_a", "read_sql_template", "{\"templates\":[]}"),
            ChatMessage(Role.ASSISTANT, "Calling search_project."),
            ChatMessage.toolResult("toolu_b", "search_project", "no matches"),
            ChatMessage(Role.ASSISTANT, "There is no such template."),
        )

        val conversation = ClaudeRequestBuilder.conversation(history, "Now count the notes", null, ledger::content)

        assertEquals(2, conversation.nativeHits)
        assertEquals(
            "user:text assistant:tool_use user:tool_result assistant:tool_use user:tool_result assistant:text user:text",
            ClaudeRequestBuilder.shape(conversation.messages),
        )
        assertEquals("There is no such template.", conversation.messages.getJSONObject(5).getString("content"))
    }

    @Test
    fun givenBlankTurns_whenMapped_thenTheyAreDropped() {
        // The API rejects an empty text content block outright.
        val history = listOf(
            ChatMessage(Role.USER, "Hello"),
            ChatMessage(Role.ASSISTANT, "   "),
            ChatMessage(Role.USER, "Still there?"),
        )
        val conversation = ClaudeRequestBuilder.conversation(history, "Answer me", null)

        assertEquals(listOf("user"), roles(conversation.messages))
    }

    @Test
    fun givenASystemTurnInHistory_whenMapped_thenItJoinsTheSystemPrompt() {
        val history = listOf(ChatMessage(Role.SYSTEM, "The project uses Compose."))
        val conversation = ClaudeRequestBuilder.conversation(history, "Add a button", "You are an agent.")

        assertEquals("You are an agent.\n\nThe project uses Compose.", conversation.system)
        assertEquals(listOf("user"), roles(conversation.messages))
    }

    @Test
    fun givenNoSystemPrompt_whenMapped_thenNoneIsSent() {
        val conversation = ClaudeRequestBuilder.conversation(emptyList(), "Hi", "  ")

        assertNull(conversation.system)
        assertFalse(ClaudeRequestBuilder.body(conversation, "claude-opus-5-5", true, config()).has("system"))
    }

    @Test
    fun givenAHistoryOpeningOnTheAssistant_whenMapped_thenAUserTurnLeads() {
        val history = listOf(ChatMessage(Role.ASSISTANT, "Earlier answer"))
        val conversation = ClaudeRequestBuilder.conversation(history, "Follow up", null)

        assertEquals(listOf("user", "assistant", "user"), roles(conversation.messages))
    }

    @Test
    fun givenABlankPromptAfterAnAssistantTurn_whenMapped_thenItIsRefusedBeforeSending() {
        // Current models reject an assistant prefill, so a conversation ending on the assistant
        // would only come back as an opaque 400.
        val history = listOf(ChatMessage(Role.USER, "Hi"), ChatMessage(Role.ASSISTANT, "Hello"))

        assertThrows(IllegalArgumentException::class.java) {
            ClaudeRequestBuilder.conversation(history, "", null)
        }
    }

    private fun hi() = ClaudeRequestBuilder.conversation(emptyList(), "Hi", null)

    @Test
    fun givenAStreamedRequest_whenBuilt_thenTemperatureIsNeverSent() {
        // A 400 on current Opus and Sonnet models.
        val body = ClaudeRequestBuilder.body(hi(), "claude-opus-5-5", true, config())

        assertFalse(body.has("temperature"))
        assertTrue(body.getBoolean("stream"))
        assertEquals("claude-opus-5-5", body.getString("model"))
    }

    @Test
    fun givenAnAgentTurnOnAnOpus4Model_whenBuilt_thenAdaptiveThinkingIsAskedFor() {
        // On Opus 4.x an omitted `thinking` means none: the agent would run without reasoning.
        val body = ClaudeRequestBuilder.body(hi(), "claude-opus-4-8", true, config())

        assertEquals("adaptive", body.getJSONObject("thinking").getString("type"))
    }

    @Test
    fun givenAnAgentTurnOnHaiku_whenBuilt_thenNoThinkingIsSent() {
        // Haiku 4.5 thinks only with a budget, and adaptive is a 400 there.
        assertFalse(ClaudeRequestBuilder.body(hi(), "claude-haiku-4-5", true, config()).has("thinking"))
    }

    @Test
    fun givenASmallJob_whenBuilt_thenItGetsNoThinkingLowEffortAndTheCallersBudget() {
        // A 512-token chat title is not an agent turn; raising it to an agent's budget at high
        // effort made the next message wait behind it.
        val title = config().apply { maxTokens = 512 }
        val body = ClaudeRequestBuilder.body(hi(), "claude-opus-4-8", false, title)

        assertFalse(body.has("thinking"))
        assertEquals(ClaudeRequestBuilder.BLOCKING_EFFORT, body.getJSONObject("output_config").getString("effort"))
        assertEquals(512, body.getInt("max_tokens"))
    }

    @Test
    fun givenAnInlineSuggestionOnHaiku55_whenBuilt_thenItGetsRoomToThinkAndLowEffort() {
        // AI Code Suggestions asks for 64 tokens. Haiku 5.5 often thinks first, and at 64 the
        // reply ended at max_tokens with nothing but a thinking block (ADFA-7286).
        val suggestion = config().apply { maxTokens = 64 }
        val body = ClaudeRequestBuilder.body(hi(), "claude-haiku-5-5", false, suggestion)

        assertEquals(ClaudeRequestBuilder.BLOCKING_THINKING_FLOOR, body.getInt("max_tokens"))
        assertEquals(ClaudeRequestBuilder.BLOCKING_EFFORT, body.getJSONObject("output_config").getString("effort"))
        assertFalse(body.has("thinking"))
    }

    @Test
    fun givenASmallJobOnAModelThatAlwaysThinks_whenBuilt_thenItGetsRoomToThinkFirst() {
        // Opus 5.5 thinks whatever it is asked; 512 tokens could be spent before the reply began.
        val title = config().apply { maxTokens = 512 }

        assertEquals(
            ClaudeRequestBuilder.BLOCKING_THINKING_FLOOR,
            ClaudeRequestBuilder.body(hi(), "claude-opus-5-5", false, title).getInt("max_tokens")
        )
    }

    @Test
    fun givenAnAgentTurn_whenBuilt_thenItGetsTheFullBudget() {
        // AI Core asks for 4096, which thinking alone can use up before a word of reply.
        assertEquals(
            ClaudeRequestBuilder.STREAMING_MAX_TOKENS,
            ClaudeRequestBuilder.body(hi(), "claude-opus-5-5", true, config()).getInt("max_tokens")
        )
    }

    @Test
    fun givenAModelWithASmallerCap_whenBuilt_thenTheBudgetIsHeldToIt() {
        // Opus 4 takes 32K; asking it for 64K is a 400 on every turn.
        assertEquals(32_000, ClaudeRequestBuilder.body(hi(), "claude-opus-4-20250514", true, config()).getInt("max_tokens"))
        val listed = ModelCapabilities(maxTokens = 8_192)
        assertEquals(
            8_192,
            ClaudeRequestBuilder.body(hi(), "claude-new-model", true, config(), known = listed).getInt("max_tokens")
        )
    }

    @Test
    fun givenWhatTheCatalogSaid_whenBuilt_thenItOverridesTheStaticRules() {
        // A model the static tables would give effort and thinking, listed as taking neither.
        val bare = ModelCapabilities(adaptiveThinking = false, effort = false)
        val body = ClaudeRequestBuilder.body(hi(), "claude-opus-4-8", true, config(), known = bare)

        assertFalse(body.has("thinking"))
        assertFalse(body.has("output_config"))
    }

    @Test
    fun givenAnOversizedTokenCap_whenBuilt_thenItIsHeldAtTheCeiling() {
        val conversation = ClaudeRequestBuilder.conversation(emptyList(), "Hi", null)
        val huge = config().apply { maxTokens = 1_000_000 }

        assertEquals(
            ClaudeRequestBuilder.STREAMING_MAX_TOKENS,
            ClaudeRequestBuilder.body(conversation, "claude-haiku-4-5", true, huge).getInt("max_tokens")
        )
    }

    @Test
    fun givenACurrentModel_whenBuilt_thenEffortAndFallbacksAreSentWithTheirBeta() {
        val body = ClaudeRequestBuilder.body(
            ClaudeRequestBuilder.conversation(emptyList(), "Hi", null), "claude-opus-5-5", true, config()
        )

        assertEquals(ClaudeRequestBuilder.STREAMING_EFFORT, body.getJSONObject("output_config").getString("effort"))
        assertEquals("default", body.getString("fallbacks"))
        assertEquals(listOf(ClaudeModelTraits.SERVER_FALLBACK_BETA), ClaudeRequestBuilder.betas("claude-opus-5-5"))
    }

    @Test
    fun givenHaiku_whenBuilt_thenNeitherEffortNorFallbacksAreSent() {
        // Effort is a 400 on Haiku 4.5, and so is a fallbacks parameter it does not list.
        val body = ClaudeRequestBuilder.body(
            ClaudeRequestBuilder.conversation(emptyList(), "Hi", null), "claude-haiku-4-5", true, config()
        )

        assertFalse(body.has("output_config"))
        assertFalse(body.has("fallbacks"))
        assertTrue(ClaudeRequestBuilder.betas("claude-haiku-4-5").isEmpty())
    }

    @Test
    fun givenTools_whenBuilt_thenTheyAreDeclared() {
        val tools = listOf(ToolDefinition("read_file", "Read a file", null))
        val body = ClaudeRequestBuilder.body(
            ClaudeRequestBuilder.conversation(emptyList(), "Hi", null), "claude-opus-5-5", true, config(), tools
        )

        assertEquals("read_file", body.getJSONArray("tools").getJSONObject(0).getString("name"))
    }

    @Test
    fun givenNoTools_whenBuilt_thenNoToolsKeyIsSent() {
        val body = ClaudeRequestBuilder.body(
            ClaudeRequestBuilder.conversation(emptyList(), "Hi", null), "claude-opus-5-5", true, config()
        )

        assertFalse(body.has("tools"))
    }

    @Test
    fun givenStopSequences_whenBuilt_thenOnlyTheNonBlankOnesAreSent() {
        val withStops = config().apply { stopSequences = listOf("", "END") }
        val body = ClaudeRequestBuilder.body(
            ClaudeRequestBuilder.conversation(emptyList(), "Hi", null), "claude-opus-5-5", false, withStops
        )

        assertEquals(1, body.getJSONArray("stop_sequences").length())
        assertEquals("END", body.getJSONArray("stop_sequences").getString(0))
    }

    @Test
    fun givenOnlyWhitespaceStopSequences_whenBuilt_thenNoStopSequencesAreSent() {
        // The API rejects a whitespace-only stop sequence with a 400 (ADFA-7286).
        val withStops = config().apply { stopSequences = listOf("\n\n", " ") }
        val body = ClaudeRequestBuilder.body(
            ClaudeRequestBuilder.conversation(emptyList(), "Hi", null), "claude-opus-5-5", false, withStops
        )

        assertFalse(body.has("stop_sequences"))
    }

    @Test
    fun givenABlankAndARealStopSequence_whenBuilt_thenOnlyTheRealOneIsSent() {
        val withStops = config().apply { stopSequences = listOf("\n\n", "```") }
        val body = ClaudeRequestBuilder.body(
            ClaudeRequestBuilder.conversation(emptyList(), "Hi", null), "claude-opus-5-5", false, withStops
        )

        assertEquals(1, body.getJSONArray("stop_sequences").length())
        assertEquals("```", body.getJSONArray("stop_sequences").getString(0))
    }

    @Test
    fun givenAnyRequest_whenBuilt_thenThePrefixIsMarkedForCaching() {
        // An agent run re-sends the same system prompt and tool list on every turn.
        val body = ClaudeRequestBuilder.body(
            ClaudeRequestBuilder.conversation(emptyList(), "Hi", null), "claude-opus-5-5", true, config()
        )

        assertEquals("ephemeral", body.getJSONObject("cache_control").getString("type"))
    }

    /** Compares JSON as parsed: the JVM's org.json does not keep key order, the API does not care. */
    private fun assertJson(expected: String, actual: org.json.JSONArray?) {
        assertEquals(plain(org.json.JSONArray(expected)), plain(actual))
    }

    private fun plain(value: Any?): Any? = when (value) {
        is org.json.JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
        is org.json.JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
        else -> value
    }
}
