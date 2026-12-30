package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class AahPlanNoticeFallbackTest {
    private data class Trace(val result: RunResult, val last: JsonObject, val sends: Int, val reports: List<String>)

    private suspend fun runPlan(turn: AgentTurn, status: Int = 200, reply: (Int) -> JsonArray): Trace {
        var sends = 0
        var credentials = 0
        var reservations = 0
        lateinit var last: JsonObject
        val reports = mutableListOf<String>()
        val settings = ProviderSettings(ChatGptConnection("local", turn.model) { credentials++; "test-only" })
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val post = chain.request()
            assertTrue(post.body!!.isOneShot())
            last = Json.parseToJsonElement(Buffer().apply { post.body!!.writeTo(this) }.readUtf8()).jsonObject
            sends++
            val event = buildJsonObject {
                put("type", "response.completed")
                put("response", buildJsonObject { put("output", reply(sends)) })
            }
            Response.Builder().request(post).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .body(("data: " + event + "\n\n").toResponseBody("text/event-stream".toMediaType())).build()
        }
        return CodexProvider(settings, setOf("read_file", "write_file"), turn.mode, reports::add, http,
            reserveRequest = { reservations++; true }).use { provider ->
            val result = provider.aahEngine().run(turn)
            assertEquals(sends, credentials)
            assertEquals(sends, reservations)
            assertEquals(sends, provider.requestCount)
            Trace(result, last, sends, reports)
        }
    }

    private suspend fun readFiles(lastSize: Int): Trace {
        var dispatches = 0
        val sample = aahTestTurn(restored = listOf(aahTestMessage("history".repeat(5_000)))) { name, _ ->
            assertEquals("read_file", name)
            val length = if (++dispatches == 44) lastSize else 11_800
            buildJsonObject {
                put("success", true)
                put("contentItems", buildJsonArray { add(buildJsonObject { put("text", "a".repeat(length)) }) })
            }
        }
        val turn = AgentTurn(sample.model, TaskMode.CODE, sample.instructions, "read these files", sample.tools,
            sample.restoredItems, null, sample.accepts, sample.dispatch)
        val trace = runPlan(turn) { request ->
            if (request <= 22) JsonArray((1..2).map { index ->
                val id = 2 * request + index
                JsonObject(aahTestCall("id$id", path = "file$id", name = "read_file") +
                    ("namespace" to JsonPrimitive("aah_studio")))
            }) else JsonArray(listOf(aahTestMessage("done")))
        }
        assertEquals(44, dispatches)
        return trace
    }

    @Test fun exactFitKeepsAll44ReadResultsAndSendsOnlyOnceAfterLastTool() = runBlocking {
        // Calibrate from a real small final response, not its raw pre-namespace length.
        val small = readFiles(512)
        assertEquals(RunResult("completed", "done"), small.result)
        val items = small.last.getValue("input").jsonArray
        val notice = small.last.aahProgress()
        assertTrue("history was shortened" in notice)
        assertEquals("developer", items.last().jsonObject.getValue("role").jsonPrimitive.content)
        val inline = JsonObject(small.last + mapOf(
            "instructions" to JsonPrimitive(small.last.getValue("instructions").jsonPrimitive.content + " " + notice),
            "input" to JsonArray(items.dropLast(1)),
        ))
        val lastSize = 512 + MAX_MODEL_REQUEST_BYTES - inline.wireBytes()
        assertTrue(lastSize in 513..12_288)
        val exact = readFiles(lastSize)
        assertEquals(RunResult("completed", "done"), exact.result)
        assertEquals(23, exact.sends)
        assertTrue(exact.reports.isEmpty())
        // Every original message, namespaced call, ID and full receipt must be unchanged,
        // apart from the intentionally longer final tool result. No excerpt is good enough.
        val original = inline.getValue("input").jsonArray
        assertEquals(44, original.count { it.jsonObject["type"] == JsonPrimitive("function_call") })
        assertEquals(List(43) { 11_800 } + 512, original.filter {
            it.jsonObject["type"] == JsonPrimitive("function_call_output")
        }.map { it.jsonObject.getValue("output").jsonPrimitive.content.length })
        val last = JsonObject(original.last().jsonObject + ("output" to JsonPrimitive("a".repeat(lastSize))))
        val expected = JsonObject(inline + ("input" to JsonArray(original.dropLast(1) + last)))
        assertEquals(MAX_MODEL_REQUEST_BYTES, expected.wireBytes())
        assertEquals(expected, exact.last)
    }

    @Test fun upstream413NeverRetriesWithAnInlineNotice() = runBlocking {
        val turn = aahTestTurn(restored = listOf(aahTestMessage("old".repeat(180_000))))
        val trace = runPlan(turn, status = 413) { JsonArray(emptyList()) }
        assertEquals("failed", trace.result.status)
        assertEquals(1, trace.sends)
        assertEquals("developer", trace.last.getValue("input").jsonArray.last().jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals(1, trace.reports.size)
        assertTrue("413" in trace.reports.single())
    }
}
