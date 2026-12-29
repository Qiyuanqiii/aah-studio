package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** Exercise the real Kotlin engine, provider filter, namespace conversion and one-shot OkHttp body offline. */
class PlanCompactionBoundaryTest {
    private val tools = setOf("read_file", "write_file")
    private val oldCall = aahTestCall("old", name = "read_file")
    private val oldReceipt = buildJsonObject {
        put("type", "function_call_output"); put("call_id", "old"); put("output", "")
    }

    private fun turn(pad: Int, image: Boolean, compactedRules: String? = null,
        recent: List<JsonObject> = emptyList()): AgentTurn {
        val t = aahTestTurn(toolNames = tools)
        return AgentTurn(t.model, t.mode, compactedRules ?: t.instructions,
            if (image) t.prompt else "Review this text: " + "a".repeat(pad), t.tools,
            (if (compactedRules == null) listOf(oldCall, oldReceipt) else emptyList()) + recent,
            if (image) "data:image/png;base64," + "A".repeat(pad) else null, t.accepts, t.dispatch)
    }

    private class Attempt(val result: RunResult, val requests: List<ByteArray>, val credentials: Int,
        val reservations: Int, val reports: List<String>)

    private suspend fun run(turn: AgentTurn): Attempt {
        val bodies = mutableListOf<ByteArray>()
        val errors = mutableListOf<String>()
        var credentials = 0
        var reservations = 0
        val plan = ProviderSettings(ChatGptConnection("local", turn.model) { credentials++; "local-fixture" })
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = requireNotNull(request.body)
            assertTrue(body.isOneShot())
            bodies += Buffer().apply { body.writeTo(this) }.readByteArray()
            val event = buildJsonObject {
                put("type", "response.completed")
                put("response", buildJsonObject { put("output", JsonArray(listOf(aahTestMessage("done")))) })
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body(("data: " + event + "\n\n").toResponseBody("text/event-stream".toMediaType())).build()
        }
        return CodexProvider(plan, tools, turn.mode, errors::add, http,
            reserveRequest = { reservations++; true }).use { provider ->
            val result = provider.aahEngine().run(turn)
            assertEquals(bodies.size, provider.requestCount)
            Attempt(result, bodies, credentials, reservations, errors)
        }
    }

    private suspend fun boundary(image: Boolean) {
        // Calibrate using the *already compacted* equivalent through the real wire builder.
        // The shortening notice is mandatory; don't manufacture headroom by omitting it.
        val history = AahResponses(turn(0, image))
        val rules = history.measuredRequest(history.measuredRequest().wireBytes - 1).body
            .getValue("instructions").jsonPrimitive.content
        assertTrue("history was shortened" in rules)
        val pad = MAX_MODEL_REQUEST_BYTES - run(turn(0, image, rules)).requests.single().size
        val canonical = run(turn(pad, image, rules)).requests.single()
        assertEquals(MAX_MODEL_REQUEST_BYTES, canonical.size)

        val exact = run(turn(pad, image))
        assertEquals(RunResult("completed", "done"), exact.result)
        assertArrayEquals(canonical, exact.requests.single())
        assertEquals(1, exact.credentials)
        assertEquals(1, exact.reservations)
        assertTrue(exact.reports.isEmpty())

        val over = run(turn(pad + 1, image))
        assertEquals("failed", over.result.status)
        assertTrue("512 KiB" in over.result.message)
        assertEquals(listOf(over.result.message), over.reports)
        assertTrue(over.requests.isEmpty())
        assertEquals(0, over.credentials)
        assertEquals(0, over.reservations)
    }

    @Test fun keepsANewerCompleteExchangeWhenDroppingOnlyTheOlderPairMakesItFit() = runBlocking {
        val recent = listOf(
            AahResponses(aahTestTurn()).request().getValue("input").jsonArray.single().jsonObject,
            aahTestCall("recent", name = "read_file"),
            JsonObject(oldReceipt + ("call_id" to JsonPrimitive("recent"))),
            aahTestMessage("newer answer"),
        )
        val history = AahResponses(turn(0, false, recent = recent))
        val rules = history.measuredRequest(history.measuredRequest().wireBytes - 1).body
            .getValue("instructions").jsonPrimitive.content
        val pad = MAX_MODEL_REQUEST_BYTES - run(turn(0, false, rules, recent)).requests.single().size
        val canonical = run(turn(pad, false, rules, recent)).requests.single()
        assertEquals(MAX_MODEL_REQUEST_BYTES, canonical.size)
        val actual = run(turn(pad, false, recent = recent))
        assertEquals(RunResult("completed", "done"), actual.result)
        assertArrayEquals(canonical, actual.requests.single())
        assertEquals(1, actual.credentials)
        assertEquals(1, actual.reservations)
    }

    @Test fun removablePairBesideExactOrOneByteOversizeMandatoryText() = runBlocking { boundary(image = false) }
    @Test fun removablePairBesideExactOrOneByteOversizeMandatoryImage() = runBlocking { boundary(image = true) }
}
