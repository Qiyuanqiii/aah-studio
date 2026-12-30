package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ChatGptWireBudgetTest {
    private val allowed = setOf("read_file", "write_file")

    private fun nearLimit(removable: Boolean): AgentTurn {
        fun turn(pad: Int) = if (removable) aahTestTurn(restored = listOf(aahTestMessage("x".repeat(pad))))
            else aahTestTurn(image = "data:image/png;base64," + "A".repeat(pad))
        return turn(MAX_MODEL_REQUEST_BYTES - AahResponses(turn(0)).measuredRequest().wireBytes)
    }

    @Test fun aPlanNamespaceCannotFailAnOtherwiseCompactableTurnOrSpendARetry() = runBlocking {
        val turn = nearLimit(removable = true)
        val old = turn.restoredItems.single()
        val prepared = mutableListOf<JsonObject>()
        val sent = mutableListOf<JsonObject>()
        var credentials = 0
        val plan = ProviderSettings(ChatGptConnection("local", "fixture") { credentials++; "local-test" })
        val result = AahEngine.withTransport { measured ->
            prepared += measured.body
            val request = Request.Builder().apply {
                configureModelRequest(plan, measured.body.toString().toByteArray(), allowed, measured.wireBytes)
            }.build()
            val bytes = Buffer().apply { request.body!!.writeTo(this) }.readByteArray()
            assertTrue(bytes.size <= MAX_MODEL_REQUEST_BYTES)
            sent += Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            AahResponse(JsonArray(listOf(aahTestMessage("done"))))
        }.run(turn)
        assertEquals(RunResult("completed", "done"), result)
        assertEquals(2, prepared.size)
        assertEquals(MAX_MODEL_REQUEST_BYTES, prepared.first().wireBytes())
        assertTrue(old in prepared.first().getValue("input").jsonArray)
        assertFalse(old in sent.single().getValue("input").jsonArray)
        assertTrue("history was shortened" in sent.single().toString())
        assertEquals(1, credentials)
    }

    @Test fun nonDiscardableInputFailsLocallyWithNoAuthorizationOrSend() = runBlocking {
        val turn = nearLimit(removable = false)
        val errors = mutableListOf<String>()
        val plan = ProviderSettings(ChatGptConnection("local", "fixture") { error("unexpected credential") })
        val outcome = AahEngine.withTransport(reportLocalLimit = errors::add) { measured ->
            Request.Builder().configureModelRequest(plan, measured.body.toString().toByteArray(), allowed, measured.wireBytes)
            error("unexpected send")
        }.run(turn)
        assertEquals("failed", outcome.status)
        assertEquals(listOf(outcome.message), errors)
        assertTrue("512 KiB" in outcome.message)
    }

    @Test fun localBudgetUsesTheLargerOfFilteredAndNamespacedEnvelopes() {
        val plan = ProviderSettings(ChatGptConnection("local", "fixture") { error("unexpected credential") })
        val original = AahResponses(nearLimit(removable = true)).measuredRequest()
        // Models may filter fields out, while adding a namespace for every tool. Exercise both directions.
        for (size in listOf(0, 2000)) {
            val filtered = if (size == 0) original.body else JsonObject(original.body + ("metadata" to JsonPrimitive("x".repeat(size))))
            val bytes = filtered.toString().toByteArray()
            val finalSize = chatGptRequest(filtered, "fixture", allowed).toByteArray().size
            val failure = assertThrows(AahRequestFailure::class.java) {
                Request.Builder().configureModelRequest(plan, bytes, allowed, original.wireBytes)
            }
            val flatLimit = requireNotNull(failure.localInputLimit)
            val projected = requireNotNull(failure.projectedBudget)
            // Both constraints must agree with independent serialization, even if the
            // candidate has a different mix of system roles and already-null namespaces.
            val pair = listOf(JsonObject(aahTestCall("past", name = "read_file") + ("namespace" to JsonNull)),
                buildJsonObject { put("type", "function_call_output"); put("call_id", "past"); put("output", "") })
            val system = JsonObject(original.body.getValue("input").jsonArray.last().jsonObject + ("role" to JsonPrimitive("system")))
            assertEquals(minOf(MAX_MODEL_REQUEST_BYTES, MAX_MODEL_REQUEST_BYTES - (bytes.size - original.wireBytes)), flatLimit)
            for (extra in listOf(emptyList(), listOf(system), pair, listOf(system) + pair)) {
                val items = JsonArray(extra + original.body.getValue("input").jsonArray)
                val candidate = JsonObject(original.body + ("input" to items))
                val candidateWire = chatGptRequest(JsonObject(filtered + ("input" to items)), "fixture", allowed).encodeToByteArray().size
                val variableBytes = items.sumOf { projected.itemDelta(it.jsonObject) }
                assertEquals(candidateWire, candidate.wireBytes() + variableBytes + MAX_MODEL_REQUEST_BYTES - projected.limit)
            }
            assertTrue(maxOf(bytes.size, finalSize) > MAX_MODEL_REQUEST_BYTES)
            val relay = assertThrows(PlanFailure::class.java) {
                Request.Builder().configureModelRequest(plan, bytes, allowed)
            }
            assertTrue(relay.tooLarge)
        }
    }
}
