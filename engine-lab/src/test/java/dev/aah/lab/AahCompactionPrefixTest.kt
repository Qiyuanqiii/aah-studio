package dev.aah.lab

import kotlinx.serialization.json.*
import okhttp3.Request
import okio.Buffer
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

    // Capture the actual POST body after BYOK / plan routing, not just the engine's JsonObject.
    private fun ProviderSettings.wire(request: ModelRequest): JsonObject {
        val post = Request.Builder().apply {
            configureModelRequest(this@wire, request.body.toString().toByteArray(Charsets.UTF_8), setOf("read_file", "write_file"))
        }.build()
        assertEquals(responsesUrl, post.url)
        return Json.parseToJsonElement(Buffer().apply { post.body!!.writeTo(this) }.readUtf8()).jsonObject
    }

    @Test fun resumedProNoticeIsSystemOnWireWithoutInventingAUserTurn() =
        verifyResume(ProviderSettings(ProviderSettings.DEFAULT_BASE, "deepseek-v4-pro", "test"), "system")

    @Test fun resumedFlashNoticeRemainsDeveloperOnWire() =
        verifyResume(ProviderSettings(ProviderSettings.DEFAULT_BASE, "deepseek-flash", "test"), "developer")

    @Test fun resumedPlanNoticeRemainsDeveloperOnWire() =
        verifyResume(ProviderSettings(ChatGptConnection("local", "fixture") { "test" }), "developer")

    private fun verifyResume(settings: ProviderSettings, hostRole: String) {
        val originalTask = buildJsonObject {
            put("type", "message")
            put("role", "user")
            put("content", buildJsonArray { add(buildJsonObject { put("type", "input_text"); put("text", "original task") }) })
        }
        val restoredCall = aahTestCall("checkpoint", name = "read_file")
        val restoredOutput = buildJsonObject {
            put("type", "function_call_output"); put("call_id", "checkpoint"); put("output", "saved private text")
        }
        val resumed = AahResponses(aahTestTurn(model = settings.model, restored = listOf(
            aahTestMessage("old".repeat(5000)), originalTask, restoredCall, restoredOutput,
        )))
        fun wire() = settings.wire(resumed.measuredRequest(4096))
        fun inputs(body: JsonObject) = body.getValue("input").jsonArray.map { it.jsonObject }
        val first = wire()
        val liveCall = resumed.accept(JsonArray(listOf(aahTestCall("next", name = "write_file")))).calls.single()
        resumed.record(liveCall, buildJsonObject {
            put("success", false)
            put("contentItems", buildJsonArray { add(buildJsonObject { put("text", "new private text") }) })
        })
        val second = wire()
        assertEquals(JsonPrimitive("rules"), first["instructions"])
        assertEquals(first["instructions"], second["instructions"])
        val before = inputs(first)
        val after = inputs(second)
        assertEquals(hostRole, before.last().getValue("role").jsonPrimitive.content)
        assertEquals(hostRole, after.last().getValue("role").jsonPrimitive.content)
        val users = after.filter { it["role"] == JsonPrimitive("user") }
        assertEquals(listOf("original task", "task"), users.map {
            it.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
        })
        assertEquals(before.dropLast(1), after.take(before.size - 1))
        assertEquals(listOf("checkpoint", "checkpoint", "next", "next"),
            after.mapNotNull { it["call_id"]?.jsonPrimitive?.content })
        assertEquals(restoredOutput, after.single {
            it["type"] == JsonPrimitive("function_call_output") && it["call_id"] == JsonPrimitive("checkpoint")
        })
        assertTrue("Do not repeat completed actions" in first.aahProgress())
        assertTrue("write_file:failed" in second.aahProgress())
        assertFalse("private text" in second.aahProgress())
        assertEquals(second, wire())
    }

    @Test fun compactInlineFallbackPreservesMandatoryInputOnAnExactByteBoundary() {
        for (model in listOf("fixture", "deepseek-v4-pro")) verifyInlineBoundary(model)
    }

    private fun verifyInlineBoundary(model: String) {
        fun fresh() = AahResponses(aahTestTurn(model = model, restored = listOf(aahTestMessage("large".repeat(3000))),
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
