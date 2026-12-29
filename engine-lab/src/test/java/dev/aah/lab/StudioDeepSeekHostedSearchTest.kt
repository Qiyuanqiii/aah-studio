package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StudioDeepSeekHostedSearchTest {
    private val key = "fixture-deepseek-key"
    private val args = buildJsonObject { put("query", "Compose 日期"); put("count", 2) }

    private class Transport {
        val requests = mutableListOf<Request>()
        var body = "{}"
        var status = 200
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .body(body.toResponseBody()).build()
        }.build()
    }

    private fun advertised(t: Transport, mode: StudioWebMode = StudioWebMode.HOSTED,
        base: String = "https://api.deepseek.com/v1", reserve: () -> Boolean = { true },
        record: (ResponsesUsage) -> Unit = {}) =
        StudioExtensionTools(StudioExtensionSettings(mode), ProviderSettings(base, "deepseek-v4-pro", key),
            null, webHttp = t.http, reserveHosted = reserve, recordHosted = record)
            .tools().filter { it.name.startsWith("web_") }

    private fun fixture(content: String = "[]", resultId: String = "search_1") = """
        {"usage":{"input_tokens":90,"cache_creation_input_tokens":4,"cache_read_input_tokens":6,"output_tokens":9},
         "content":[{"type":"server_tool_use","name":"web_search","id":"search_1"},
           {"type":"web_search_tool_result","tool_use_id":"$resultId","content":$content},
           {"type":"text","text":"model summary","citations":[{"url":"https://a.test/","cited_text":"generated citation fragment"}]}]}
    """.trimIndent()

    @Test fun settingsMigrateAndDowngradeWithoutImplicitPaidSearch() {
        assertEquals(StudioWebMode.OFF, StudioWebMode.read(JSONObject()))
        assertEquals(StudioWebMode.DIRECT, StudioWebMode.read(JSONObject().put("web", true)))
        assertEquals(StudioWebMode.OFF, StudioWebMode.read(JSONObject().put("web", false)))
        assertEquals(StudioWebMode.OFF, StudioWebMode.read(JSONObject().put("webMode", "unknown").put("web", true)))
        for (mode in StudioWebMode.entries) {
            val json = JSONObject()
            mode.write(json)
            assertEquals(mode, StudioWebMode.read(json))
            assertEquals(mode == StudioWebMode.DIRECT, json.getBoolean("web"))
        }
    }

    @Test fun registrationDoesNotSpendTokensAndHostedDoesNotAdvertiseAPaidFetch() {
        val t = Transport()
        val never = { throw AssertionError("discovery reserved a request") }
        assertTrue(advertised(t, StudioWebMode.OFF, reserve = never).isEmpty())
        assertEquals(listOf("web_search","web_fetch"), advertised(t, StudioWebMode.DIRECT, reserve = never).map { it.name })
        for (base in listOf("https://api.deepseek.com", "https://api.deepseek.com/v1/")) {
            assertEquals(listOf("web_search"), advertised(t, base = base, reserve = never).map { it.name })
        }
        for (base in listOf("https://api.deepseek.com.example.test", "https://api.deepseek.com:444",
                "https://api.deepseek.com/custom", "https://chatgpt.com/backend-api/codex")) {
            assertTrue(advertised(t, base = base, reserve = never).isEmpty())
        }
        assertTrue(t.requests.isEmpty())
    }

    @Test fun approvedQueryUsesCanonicalWireAndAccountsForSeparateModelTokens() = runBlocking {
        val t = Transport()
        t.body = fixture("""[{"type":"web_search_result","url":"https://a.test/","title":"A"},
            {"type":"web_search_result","url":"https://a.test/","title":"duplicate"},
            {"type":"web_search_result","url":"https://b.test","snippet":"retrieved excerpt"},
            {"type":"web_search_result","url":"https://c.test"}]""")
        var reserved = 0
        val usage = mutableListOf<ResponsesUsage>()
        val result = parseStudioJsonObject(advertised(t, reserve = { reserved++; true }, record = usage::add).single().execute(args))
        val wire = t.requests.single()
        assertEquals("POST", wire.method)
        assertEquals("https://api.deepseek.com/anthropic/v1/messages", wire.url.toString())
        assertEquals(key, wire.header("x-api-key"))
        assertEquals("2023-06-01", wire.header("anthropic-version"))
        assertNull(wire.header("Authorization"))
        val body = parseStudioJsonObject(Buffer().apply { wire.body!!.writeTo(this) }.readUtf8())
        assertEquals("deepseek-flash", body.toolString("model"))
        assertEquals(JsonPrimitive(512), body["max_tokens"])
        assertEquals("disabled", body.getValue("thinking").jsonObject.toolString("type"))
        val tool = body.getValue("tools").jsonArray.single().jsonObject
        assertEquals("web_search_20250305", tool.toolString("type"))
        assertEquals("web_search", tool.toolString("name"))
        assertEquals(JsonPrimitive(1), tool["max_uses"])
        assertTrue(body.getValue("messages").jsonArray.single().jsonObject.toolString("content")!!.endsWith("Compose 日期"))
        assertFalse(key in body.toString())
        assertEquals(1, reserved)
        assertEquals(ResponsesUsage(109,100,6), usage.single())
        val rows = result.getValue("results").jsonArray
        assertEquals(listOf("https://a.test/","https://b.test/"), rows.map { it.jsonObject.toolString("url") })
        assertFalse(rows.first().jsonObject.containsKey("summary"))
        assertEquals("retrieved excerpt", rows.last().jsonObject.toolString("summary"))
        assertEquals(JsonPrimitive(true), result["truncated"])
        assertEquals(JsonPrimitive(true), result["untrusted"])
    }

    @Test fun noResultAndProviderErrorsNeverTryStandaloneSearchAndErrorBodyStaysPrivate() {
        val t = Transport()
        for (body in listOf("""{"content":[{"type":"text","text":"no tool call"}]}""",
                fixture(resultId = "other"), fixture("""{"type":"web_search_tool_result_error"}"""))) {
            t.body = body
            assertThrows(StudioExtensionToolException::class.java) { runBlocking { advertised(t).single().execute(args) } }
        }
        t.status = 429; t.body = key
        val e = assertThrows(StudioExtensionToolException::class.java) { runBlocking { advertised(t).single().execute(args) } }
        assertTrue("429" in e.message.orEmpty() && key !in e.message.orEmpty())
        assertEquals(List(4) { "/anthropic/v1/messages" }, t.requests.map { it.url.encodedPath })
    }

    @Test fun ambiguousOrPausedResponsesAreNotReportedAsCompletedSearches() {
        val t = Transport()
        val base = parseStudioJsonObject(fixture())
        val blocks = base.getValue("content").jsonArray
        val reordered = JsonArray(listOf(blocks[1], blocks[0]))
        val duplicate = JsonArray(blocks + blocks[1])
        for (response in listOf(JsonObject(base + ("content" to reordered)), JsonObject(base + ("content" to duplicate)),
                JsonObject(base + ("stop_reason" to JsonPrimitive("pause_turn"))))) {
            t.body = response.toString()
            assertThrows(StudioExtensionToolException::class.java) { runBlocking { advertised(t).single().execute(args) } }
        }
        assertEquals(3, t.requests.size)
        assertTrue(t.requests.all { it.url.encodedPath == "/anthropic/v1/messages" })
    }

    @Test fun reportTokensEvenIfSearchDidNotRunAndNeverInventCacheHits() {
        val t = Transport()
        t.body = fixture(resultId = "wrong")
        val reports = mutableListOf<ResponsesUsage>()
        val tool = advertised(t, record = reports::add).single()
        assertThrows(StudioExtensionToolException::class.java) { runBlocking { tool.execute(args) } }
        assertEquals(109L, reports.single().totalTokens)
        t.body = fixture().replace("\"cache_read_input_tokens\":6", "\"cache_read_input_tokens\":\"6\"")
        val empty = runBlocking { parseStudioJsonObject(tool.execute(args)) }
        assertEquals(0, empty.getValue("results").jsonArray.size)
        assertEquals(1, reports.size)
    }

    @Test fun exhaustedBudgetAndInvalidQueryDoNotSendAnyRequest() {
        val t = Transport()
        var reservations = 0
        val tool = advertised(t, reserve = { reservations++; false }).single()
        assertThrows(IllegalArgumentException::class.java) { runBlocking {
            tool.execute(buildJsonObject { put("query", " ") })
        } }
        assertThrows(StudioExtensionToolException::class.java) { runBlocking { tool.execute(args) } }
        assertEquals(1, reservations)
        assertTrue(t.requests.isEmpty())
    }

    @Test fun onlyPublicSourceFieldsLeaveAdapterAndNestedJsonIsBounded() = runBlocking {
        val t = Transport()
        val content = (1..8).map { index -> buildJsonObject {
            put("type", "web_search_result")
            put("url", if (index == 1) "https://user:secret@skip.test/" else if (index == 2) "data:text/plain,none" else "https://example.test/$index")
            put("title", "正文📖\\\"".repeat(200)); put("snippet", "小$index".repeat(1000) + key)
            put("encrypted_content", "opaque marker")
        }}
        t.body = fixture(JsonArray(content).toString())
        val out = advertised(t).single().execute(buildJsonObject { put("query", "sources"); put("count",10) })
        assertTrue(out.workflowStringBytes() <= MAX_PROJECT_RESULT_BYTES)
        assertTrue("opaque marker" !in out && "generated citation" !in out && key !in out && "skip.test" !in out)
        assertTrue(parseStudioJsonObject(out).getValue("results").jsonArray.isNotEmpty())
    }
}
