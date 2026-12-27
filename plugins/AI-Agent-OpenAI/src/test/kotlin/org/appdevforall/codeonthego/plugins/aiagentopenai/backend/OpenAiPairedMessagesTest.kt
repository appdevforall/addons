package org.appdevforall.codeonthego.plugins.aiagentopenai.backend

import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage.Role
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Tool results sent as `tool_calls` and `tool` messages when the ledger holds the call (ADFA-7340). */
class OpenAiPairedMessagesTest {

    private val saved = CallLedger.SavedTurn(
        "",
        listOf(
            CallLedger.SavedCall("call_a", "read_file", "{\"path\": \"a.kt\"}"),
            CallLedger.SavedCall("call_b", "respond", "{}"),
        ),
    )

    private val ledger = CallLedger().apply { record(saved) }

    private val history = listOf(
        ChatMessage(Role.USER, "read a"),
        ChatMessage(Role.ASSISTANT, "Calling read_file with path=a.kt."),
        ChatMessage.toolResult("call_b", "respond", "Not run."),
        ChatMessage.toolResult("call_a", "read_file", "a contents"),
    )

    @Test
    fun givenResultsTheLedgerHolds_whenBuilt_thenTheCallsGoBackAsSentAndEachIdGetsOneToolMessage() {
        val built = OpenAiRequestBuilder.paired(history, "", "sys", ledger::turn)

        assertEquals(1, built.nativeHits)
        assertJson(
            """[{"role":"system","content":"sys"},{"role":"user","content":"read a"},""" +
                """{"role":"assistant","content":null,"tool_calls":[""" +
                """{"id":"call_a","type":"function","function":{"name":"read_file","arguments":"{\"path\": \"a.kt\"}"}},""" +
                """{"id":"call_b","type":"function","function":{"name":"respond","arguments":"{}"}}]},""" +
                """{"role":"tool","tool_call_id":"call_a","content":"a contents"},""" +
                """{"role":"tool","tool_call_id":"call_b","content":"Not run."}]""",
            built.messages,
        )
        assertEquals("system user assistant+tool_calls tool tool", OpenAiRequestBuilder.shape(built.messages))
    }

    @Test
    fun givenARunThatAnsweredThroughRespond_whenAFollowUpIsBuilt_thenTheAnswerIsTheAssistantMessageBeforeIt() {
        // AI Core keeps a native respond's answer as the last ASSISTANT turn (ADFA-7340).
        val built = OpenAiRequestBuilder.paired(history + ChatMessage(Role.ASSISTANT, "Read it."), "now b", null, ledger::turn)

        assertEquals("user assistant+tool_calls tool tool assistant user", OpenAiRequestBuilder.shape(built.messages))
        assertEquals("Read it.", built.messages.getJSONObject(4).getString("content"))
    }

    @Test
    fun givenUserTextAfterPairedResults_whenBuilt_thenItFollowsTheToolMessages() {
        val built = OpenAiRequestBuilder.paired(history, "thanks", null, ledger::turn)

        val last = built.messages.getJSONObject(built.messages.length() - 1)
        assertEquals("user", last.getString("role"))
        assertEquals("thanks", last.getString("content"))
    }

    @Test
    fun givenTheTurnHadText_whenBuilt_thenItIsTheAssistantContent() {
        val withText = CallLedger().apply { record(CallLedger.SavedTurn("Reading.", saved.calls)) }

        val built = OpenAiRequestBuilder.paired(history, "", null, withText::turn)

        assertEquals("Reading.", built.messages.getJSONObject(1).getString("content"))
    }

    @Test
    fun givenResultsTheLedgerDoesNotHold_whenBuilt_thenTheyGoAsUserTurnsAsBefore() {
        val built = OpenAiRequestBuilder.paired(history, "", null, CallLedger()::turn)

        assertEquals(1, built.nativeMisses)
        assertEquals("user user", (2..3).joinToString(" ") { built.messages.getJSONObject(it).getString("role") })
        assertEquals("Calling read_file with path=a.kt.", built.messages.getJSONObject(1).getString("content"))
    }

    @Test
    fun givenOnlySomeCallsAnswered_whenBuilt_thenTheWholeGroupGoesAsText() {
        // Every tool_call needs its tool message, or the server refuses the request.
        val built = OpenAiRequestBuilder.paired(history.dropLast(1), "", null, ledger::turn)

        assertEquals(0, built.nativeHits)
        assertEquals("user", built.messages.getJSONObject(2).getString("role"))
    }

    @Test
    fun givenAHistoryEndingOnResults_whenTheBlankPromptIsBuilt_thenNoEmptyUserTurnFollows() {
        val built = OpenAiRequestBuilder.paired(history, "", null, ledger::turn)

        assertEquals("tool", built.messages.getJSONObject(built.messages.length() - 1).getString("role"))
    }

    private fun assertJson(expected: String, actual: JSONArray) {
        assertEquals(plain(JSONArray(expected)), plain(actual))
    }

    private fun plain(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
        JSONObject.NULL -> null
        else -> value
    }
}
