package org.appdevforall.codeonthego.plugins.aiagentgemini.backend

import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService.ChatMessage.Role
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Tool results sent back as functionCall/functionResponse pairs when the ledger holds the call (ADFA-7340). */
class GeminiContentsTest {

    private val savedParts = JSONArray(
        """[{"text":"Reading both.","thought":true,"thoughtSignature":"CiQB+sig/=="},""" +
            """{"functionCall":{"id":"fc_a","name":"read_file","args":{"path":"a.kt"}},"thoughtSignature":"CiQBfc+sig=="},""" +
            """{"functionCall":{"name":"read_file","args":{"path":"b.kt"}}}]"""
    )

    private val synthetic = GeminiToolProtocol.toolCallOf(JSONObject().put("name", "read_file")).callId

    private val saved = CallLedger.SavedTurn(savedParts, listOf("fc_a" to "read_file", synthetic to "read_file"))

    private val ledger = CallLedger().apply { record(saved) }

    private val paired = listOf(
        ChatMessage(Role.USER, "read a and b"),
        ChatMessage(Role.ASSISTANT, "Calling read_file with path=a.kt, read_file with path=b.kt."),
        ChatMessage.toolResult(synthetic, "read_file", "b contents"),
        ChatMessage.toolResult("fc_a", "read_file", "a contents"),
    )

    @Test
    fun givenResultsTheLedgerHolds_whenBuilt_thenTheTurnGoesBackAsReceivedAndEachCallGetsOneResponse() {
        val built = GeminiContents.build(paired, "", ledger::turn)

        assertEquals(1, built.nativeHits)
        assertJson(
            """[{"role":"user","parts":[{"text":"read a and b"}]},""" +
                """{"role":"model","parts":[""" +
                """{"text":"Reading both.","thought":true,"thoughtSignature":"CiQB+sig/=="},""" +
                """{"functionCall":{"id":"fc_a","name":"read_file","args":{"path":"a.kt"}},"thoughtSignature":"CiQBfc+sig=="},""" +
                """{"functionCall":{"name":"read_file","args":{"path":"b.kt"}}}]},""" +
                """{"role":"user","parts":[""" +
                """{"functionResponse":{"id":"fc_a","name":"read_file","response":{"result":"a contents"}}},""" +
                """{"functionResponse":{"name":"read_file","response":{"result":"b contents"}}}]}]""",
            built.contents,
        )
        assertEquals(
            "user:text model:text+signature,functionCall+signature,functionCall user:functionResponse,functionResponse",
            GeminiContents.shape(built.contents),
        )
    }

    @Test
    fun givenARunThatAnsweredThroughRespond_whenAFollowUpIsBuilt_thenTheAnswerIsTheModelTurnBeforeIt() {
        // AI Core keeps a native respond's answer as the last ASSISTANT turn (ADFA-7340).
        val history = paired + ChatMessage(Role.ASSISTANT, "Both read.")

        val built = GeminiContents.build(history, "now c", ledger::turn)

        assertEquals(
            "user:text model:text+signature,functionCall+signature,functionCall user:functionResponse,functionResponse model:text user:text",
            GeminiContents.shape(built.contents),
        )
        assertEquals("Both read.", built.contents.getJSONObject(3).getJSONArray("parts").getJSONObject(0).getString("text"))
    }

    @Test
    fun givenUserTextAfterPairedResults_whenBuilt_thenItIsATextPartAfterTheResponses() {
        val built = GeminiContents.build(paired, "thanks", ledger::turn)

        val parts = built.contents.getJSONObject(2).getJSONArray("parts")
        assertEquals(3, parts.length())
        assertEquals("thanks", parts.getJSONObject(2).getString("text"))
    }

    @Test
    fun givenResultsTheLedgerDoesNotHold_whenBuilt_thenTheyGoAsUserTextAsBefore() {
        val built = GeminiContents.build(paired, "", CallLedger()::turn)

        assertEquals(0, built.nativeHits)
        assertEquals(1, built.nativeMisses)
        assertEquals(3, built.contents.length())
        assertEquals(
            "b contents\n\na contents",
            built.contents.getJSONObject(2).getJSONArray("parts").getJSONObject(0).getString("text"),
        )
    }

    @Test
    fun givenOnlySomeCallsAnswered_whenBuilt_thenTheWholeGroupGoesAsText() {
        // Gemini wants as many responses as the turn made calls.
        val built = GeminiContents.build(paired.dropLast(1), "", ledger::turn)

        assertEquals(0, built.nativeHits)
        assertEquals("b contents", built.contents.getJSONObject(2).getJSONArray("parts").getJSONObject(0).getString("text"))
    }

    @Test
    fun givenNoLedger_whenBuilt_thenTheTextPathIsWhatItWas() {
        val built = GeminiContents.build(paired, "", null)

        assertEquals(0, built.nativeMisses)
        assertEquals(
            "Calling read_file with path=a.kt, read_file with path=b.kt.",
            built.contents.getJSONObject(1).getJSONArray("parts").getJSONObject(0).getString("text"),
        )
    }

    private fun assertJson(expected: String, actual: JSONArray) {
        assertEquals(plain(JSONArray(expected)), plain(actual))
    }

    private fun plain(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
        else -> value
    }
}
