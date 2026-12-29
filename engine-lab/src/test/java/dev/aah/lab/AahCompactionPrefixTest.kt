package dev.aah.lab

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AahCompactionPrefixTest {
    @Test fun shorteningKeepsRetainedInputsAheadOfChangingReceiptsWhenTheTailFits() {
        val dropped = aahTestMessage("old".repeat(5000))
        val history = AahResponses(aahTestTurn(restored = listOf(dropped)))
        val retained = "retained result / 工程 🌏\n".repeat(120)
        val initialCall = history.accept(JsonArray(listOf(aahTestCall("primed", name = "read_file")))).calls.single()
        history.record(initialCall, buildJsonObject {
            put("success", true)
            put("contentItems", buildJsonArray { add(buildJsonObject { put("text", retained) }) })
        })
        val unshortened = history.request()
        val first = history.measuredRequest(8192)
        assertEquals(first.body.wireBytes(), first.wireBytes)
        assertFalse(dropped in first.body.getValue("input").jsonArray)
        val output = aahTestCall("one", name = "read_file")
        val call = history.accept(JsonArray(listOf(output))).calls.single()
        history.record(call, buildJsonObject {
            put("success", false)
            put("contentItems", buildJsonArray { add(buildJsonObject { put("text", "private tool result 🌏") }) })
        })
        val second = history.measuredRequest(8192)
        assertEquals(second.body.wireBytes(), second.wireBytes)
        assertEquals(second.body, history.request(8192))

        // Check both direct Responses and the separately serialized ChatGPT plan request.
        val routes = listOf<(JsonObject) -> JsonObject>({ it }, {
            Json.parseToJsonElement(chatGptRequest(it, "fixture", setOf("read_file", "write_file"))).jsonObject
        })
        for (wire in routes) {
            val before = wire(unshortened)
            val a = wire(first.body)
            val b = wire(second.body)
            assertEquals(before["instructions"], a["instructions"])
            assertEquals(a["instructions"], b["instructions"])
            assertEquals(JsonObject(a - "input").toString(), JsonObject(b - "input").toString())
            val inputs = a.getValue("input").jsonArray
            val next = b.getValue("input").jsonArray
            val prefix = JsonArray(inputs.dropLast(1)).toString()
            assertTrue(prefix.toByteArray().size > 2048)
            assertEquals(prefix, JsonArray(next.take(inputs.size - 1)).toString())
            assertEquals(JsonPrimitive("developer"), inputs.last().jsonObject["role"])
            assertTrue("history was shortened" in a.aahProgress())
            assertTrue("read_file:failed" in b.aahProgress())
            assertFalse("private tool result" in b.aahProgress())
            assertEquals(listOf("function_call", "function_call_output"),
                next.drop(inputs.size - 1).dropLast(1).map { it.jsonObject.getValue("type").jsonPrimitive.content })
        }
    }

    @Test fun compactInlineFallbackPreservesMandatoryInputOnAnExactByteBoundary() {
        fun fresh() = AahResponses(aahTestTurn(restored = listOf(aahTestMessage("large".repeat(3000))),
            image = "data:image/png;base64,//x"))
        val baseline = fresh().measuredRequest(8192)
        val exact = fresh().measuredRequest(baseline.wireBytes)
        assertEquals(baseline.body, exact.body)
        assertEquals(exact.body.wireBytes(), exact.wireBytes)
        val originalInputs = baseline.body.getValue("input").jsonArray.dropLast(1)
        val legacy = JsonObject(baseline.body + mapOf(
            "instructions" to JsonPrimitive("rules " + baseline.body.aahProgress()),
            "input" to JsonArray(originalInputs),
        ))
        val tight = fresh().measuredRequest(legacy.wireBytes())
        assertTrue(tight.wireBytes < exact.wireBytes)
        assertEquals(legacy, tight.body)
        assertEquals(tight.body.wireBytes(), tight.wireBytes)
        assertTrue("//x" in tight.body.toString())
        val failure = assertThrows(AahRequestFailure::class.java) { fresh().request(tight.wireBytes - 1) }
        assertTrue(failure.localInputTooLarge)
    }
}
