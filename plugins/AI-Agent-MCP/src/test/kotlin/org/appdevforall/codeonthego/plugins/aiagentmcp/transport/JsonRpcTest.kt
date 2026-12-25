package org.appdevforall.codeonthego.plugins.aiagentmcp.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for [JsonRpc], where a mis-shaped envelope becomes "the server returned nothing". */
class JsonRpcTest {

    @Test
    fun givenAMethodAndParams_whenARequestIsBuilt_thenItCarriesTheEnvelopeTheSpecRequires() {
        val envelope = JsonRpc.request("7", "tools/list")

        assertEquals("2.0", envelope.getString("jsonrpc"))
        assertEquals("7", envelope.getString("id"))
        assertEquals("tools/list", envelope.getString("method"))
    }

    @Test
    fun givenANotification_whenBuilt_thenItCarriesNoIdSoNoReplyIsExpected() {
        val envelope = JsonRpc.notification("notifications/initialized")

        assertFalse("a notification with an id would leave the caller waiting", envelope.has("id"))
    }

    @Test
    fun givenASuccessReply_whenParsed_thenTheResultIsReturned() {
        val reply = JsonRpc.parseReply("""{"jsonrpc":"2.0","id":"7","result":{"tools":[]}}""")

        assertEquals("7", reply?.id)
        assertFalse(reply!!.isError)
        assertTrue(reply.result!!.has("tools"))
    }

    @Test
    fun givenAnErrorReply_whenParsed_thenTheCodeAndMessageSurvive() {
        val reply = JsonRpc.parseReply(
            """{"jsonrpc":"2.0","id":"7","error":{"code":-32601,"message":"Unknown method"}}"""
        )

        assertTrue(reply!!.isError)
        assertEquals(JsonRpc.METHOD_NOT_FOUND, reply.errorCode)
        assertEquals("Unknown method", reply.errorMessage)
    }

    @Test
    fun givenAnErrorWithNoMessage_whenParsed_thenSomethingSayableIsStillReported() {
        val reply = JsonRpc.parseReply("""{"jsonrpc":"2.0","id":"7","error":{"code":-32000}}""")

        assertTrue(reply!!.isError)
        val message = reply.errorMessage!!
        assertTrue(message.isNotBlank())
        // A sentence, not the envelope's own JSON.
        assertFalse(message.contains("{"))
    }

    @Test
    fun givenABatchReply_whenParsed_thenTheAnsweringMemberIsUsed() {
        // Some servers answer a single request with a one-element batch.
        val reply = JsonRpc.parseReply(
            """[{"jsonrpc":"2.0","method":"notifications/message"},""" +
                """{"jsonrpc":"2.0","id":"7","result":{"ok":true}}]"""
        )

        assertEquals("7", reply?.id)
        assertTrue(reply!!.result!!.getBoolean("ok"))
    }

    @Test
    fun givenAnErrorThatIsNotAnObject_whenParsed_thenItIsStillReportedAsAnError() {
        // Non-conforming but common; read as an absent error it would become an empty success,
        // which tells the model the call worked and returned nothing.
        val reply = JsonRpc.parseReply("""{"jsonrpc":"2.0","id":"7","error":"internal failure"}""")

        assertTrue(reply!!.isError)
        assertEquals("internal failure", reply.errorMessage)
        assertNull(reply.result)
    }

    @Test
    fun givenANullErrorBesideAResult_whenParsed_thenTheResultIsUsed() {
        val reply = JsonRpc.parseReply("""{"jsonrpc":"2.0","id":"7","error":null,"result":{"ok":true}}""")

        assertFalse(reply!!.isError)
        assertTrue(reply.result!!.getBoolean("ok"))
    }

    @Test
    fun givenANullErrorAndNoResult_whenParsed_thenItIsNotMistakenForAnEmptySuccess() {
        val reply = JsonRpc.parseReply("""{"jsonrpc":"2.0","id":"7","error":null}""")

        assertNull(reply)
    }

    @Test
    fun givenAServerInitiatedRequest_whenParsed_thenItIsNotMistakenForAReply() {
        // This client answers nothing, so a request arriving on the stream must be ignored, not
        // reported as an empty result.
        val reply = JsonRpc.parseReply("""{"jsonrpc":"2.0","id":"1","method":"ping"}""")

        assertNull(reply)
    }

    /**
     * The org.json these tests run on turns a parse that runs out of stack into a JSONException;
     * Android's lets the StackOverflowError through. The refusal must come from the guard, before
     * either parser runs, so the type is what this asserts.
     */
    @Test
    fun givenAReplyNestedTenThousandDeep_whenParsed_thenItIsRefusedBeforeAnyParserRuns() {
        assertThrows(JsonRpc.UnparsedReplyException::class.java) { JsonRpc.parseReply("[".repeat(10_000)) }
    }

    @Test
    fun givenAWellFormedReplyNestedPastTheLimit_whenParsed_thenItIsRefused() {
        val nested = "[".repeat(JsonDepth.MAX) + "]".repeat(JsonDepth.MAX)
        val payload = """{"jsonrpc":"2.0","id":"7","result":{"tools":[],"extra":$nested}}"""

        assertThrows(JsonRpc.UnparsedReplyException::class.java) { JsonRpc.parseReply(payload) }
    }

    @Test
    fun givenAReplyOneLevelPastTheLimit_whenParsed_thenTheDepthIsTheReason() {
        val depth = JsonDepth.MAX + 1
        val failure = assertThrows(JsonRpc.UnparsedReplyException::class.java) {
            JsonRpc.parseReply("[".repeat(depth) + "]".repeat(depth))
        }

        assertEquals(JsonDepth.Refusal.TooDeep(JsonDepth.MAX).reason, failure.message)
    }

    @Test
    fun givenAReplyWithAComment_whenParsed_thenNotStrictJsonIsTheReason() {
        val payload = """{"jsonrpc":"2.0","id":"7","result":{}} // done"""

        val failure = assertThrows(JsonRpc.UnparsedReplyException::class.java) { JsonRpc.parseReply(payload) }

        assertEquals(JsonDepth.Refusal.NotStrict('/').reason, failure.message)
    }

    @Test
    fun givenValidStrictJsonAfterAByteOrderMark_whenParsed_thenItIsRead() {
        val payload = "\uFEFF" +
            """{"jsonrpc":"2.0","id":"7","result":{"n":1e5,"m":-0.5,"s":"é","a":[[],[[]],{"b":[]}]}}"""

        val result = JsonRpc.parseReply(payload)?.result

        assertEquals(1e5, result?.getDouble("n"))
        assertEquals(-0.5, result?.getDouble("m"))
        assertEquals("é", result?.getString("s"))
        assertEquals(3, result?.getJSONArray("a")?.length())
    }

    @Test
    fun givenAReplyNestedWithinTheLimit_whenParsed_thenItIsRead() {
        val depth = JsonDepth.MAX - 3
        val nested = "[".repeat(depth) + "]".repeat(depth)
        val payload = """{"jsonrpc":"2.0","id":"7","result":{"extra":$nested}}"""

        assertEquals("7", JsonRpc.parseReply(payload)?.id)
    }
}
