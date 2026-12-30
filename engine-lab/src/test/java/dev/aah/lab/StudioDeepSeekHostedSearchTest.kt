package dev.aah.lab

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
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

    private class Transport(beforeResponse: () -> Unit = {}) {
        val requests = mutableListOf<Request>()
        var body = "{}"
        var status = 200
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            beforeResponse()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .body(body.toResponseBody()).build()
        }.build()
    }

    private fun advertised(t: Transport, mode: StudioWebMode = StudioWebMode.HOSTED,
        base: String = "https://api.deepseek.com/v1", reserve: () -> Boolean = { true },
        record: (ResponsesUsage) -> Unit = {}) =
        StudioExtensionTools(StudioExtensionSettings(mode), ProviderSettings(base, "deepseek-v4-pro", key),
            null, webHttp = t.http, reserveHosted = { if (reserve()) record else null })
            .tools().filter { it.name.startsWith("web_") }

    private fun fixture(content: String = "[]", resultId: String = "search_1") = """
        {"stop_reason":"end_turn","usage":{"input_tokens":90,"cache_creation_input_tokens":4,"cache_read_input_tokens":6,"output_tokens":9},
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

    @Test fun cancellationAfterParsingKeepsExactlyOneUsageReport() = cancelAtResponseBoundary(afterRead = true)

    @Test fun cancellationBeforeReceivingTheResponseDoesNotInventUsage() = cancelAtResponseBoundary(afterRead = false)

    private fun cancelAtResponseBoundary(afterRead: Boolean) = runTest {
        val intercepted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val idle = CountDownLatch(1)
        val t = Transport {
            intercepted.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        t.http.dispatcher.idleCallback = Runnable { idle.countDown() }
        t.body = fixture()
        var reserved = 0
        val reports = CopyOnWriteArrayList<ResponsesUsage>()
        val tool = advertised(t, reserve = { reserved++; true }, record = reports::add).single()
        val call = async(start = CoroutineStart.UNDISPATCHED) { tool.execute(args) }
        try {
            assertTrue("request entered interceptor", intercepted.await(10, TimeUnit.SECONDS))
            if (afterRead) {
                release.countDown()
                // OkHttp is idle only after onResponse has returned. runTest has not
                // dispatched the waiting coroutine, so cancellation wins at resume.
                assertTrue("callback finished", idle.await(10, TimeUnit.SECONDS))
            }
            assertFalse("search already returned", call.isCompleted)
            call.cancel()
        } finally {
            release.countDown()
        }
        call.join()
        assertTrue(call.isCancelled)
        assertTrue("transport drained", idle.await(10, TimeUnit.SECONDS))
        assertEquals(1, reserved)
        assertEquals(listOf("/anthropic/v1/messages"), t.requests.map { it.url.encodedPath })
        assertEquals(if (afterRead) listOf(ResponsesUsage(109, 100, 6)) else emptyList(), reports)
    }

    @Test fun unreadableBodiesAndHttpErrorsDoNotRecordOrRetry() {
        val t = Transport()
        val reports = mutableListOf<ResponsesUsage>()
        val tool = advertised(t, record = reports::add).single()
        for ((status, body) in listOf(200 to fixture().dropLast(1), 502 to fixture())) {
            t.status = status
            t.body = body
            assertThrows(StudioExtensionToolException::class.java) { runBlocking { tool.execute(args) } }
        }
        assertTrue(reports.isEmpty())
        assertEquals(List(2) { "/anthropic/v1/messages" }, t.requests.map { it.url.encodedPath })
    }

    @Test fun checkpointFailuresAreNotReclassifiedAsRemoteResponseErrors() {
        val t = Transport()
        t.body = fixture()
        for (failure in listOf(IOException("local checkpoint"), CancellationException("cancelled checkpoint"))) {
            val tool = advertised(t, record = { throw failure }).single()
            val actual = assertThrows(failure.javaClass) { runBlocking { tool.execute(args) } }
            assertEquals(failure.javaClass, actual.javaClass)
            assertEquals(failure.message, actual.message)
        }
        assertEquals(List(2) { "/anthropic/v1/messages" }, t.requests.map { it.url.encodedPath })
    }

    @Test fun noResultAndProviderErrorsNeverTryStandaloneSearchAndErrorBodyStaysPrivate() {
        val t = Transport()
        for (body in listOf("""{"stop_reason":"end_turn","content":[{"type":"text","text":"no tool call"}]}""",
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

    private fun searchUse(id: String, name: String = "web_search") = buildJsonObject {
        put("type", "server_tool_use"); put("id", id); put("name", name)
    }

    private fun searchResult(id: String, content: JsonElement) = buildJsonObject {
        put("type", "web_search_tool_result"); put("tool_use_id", id); put("content", content)
    }

    private fun searchError(code: String) = buildJsonObject {
        put("type", "web_search_tool_result_error"); put("error_code", code)
    }

    private fun searchMessage(vararg blocks: JsonObject) = buildJsonObject {
        put("stop_reason", "end_turn")
        put("content", JsonArray(blocks.toList()))
        put("usage", parseStudioJsonObject(fixture()).getValue("usage"))
    }.toString()

    private val source = buildJsonObject {
        put("type", "web_search_result"); put("url", "https://example.test/retained"); put("title", "retrieved")
    }

    @Test fun onlyANaturallyCompletedTurnCanReturnPairedSources() {
        val complete = parseStudioJsonObject(searchMessage(searchUse("a"), searchResult("a", JsonArray(listOf(source)))))
        val reasons = listOf<JsonElement?>(
            JsonPrimitive("max_tokens"), JsonPrimitive("tool_use"), JsonPrimitive("stop_sequence"),
            JsonPrimitive("refusal"), JsonPrimitive("pause_turn"), JsonPrimitive("future_reason"),
            JsonNull, JsonPrimitive(true), null, // Explicit null, malformed, and absent.
        )
        for (reason in reasons) {
            val t = Transport()
            t.body = JsonObject(if (reason == null) complete - "stop_reason" else complete + ("stop_reason" to reason)).toString()
            var reserved = 0
            val reports = mutableListOf<ResponsesUsage>()
            val tool = advertised(t, reserve = { reserved++; true }, record = reports::add).single()
            assertThrows("stop_reason=$reason", StudioExtensionToolException::class.java) {
                runBlocking { tool.execute(args) }
            }
            assertEquals(1, reserved)
            assertEquals(ResponsesUsage(109, 100, 6), reports.single())
            val request = t.requests.single()
            assertEquals("POST", request.method)
            assertEquals("https://api.deepseek.com/anthropic/v1/messages", request.url.toString())
        }
    }

    @Test fun oneConfirmedSearchSurvivesSeparatelyPairedOverLimitAttempts() = runBlocking {
        val t = Transport()
        var reserved = 0
        val reports = mutableListOf<ResponsesUsage>()
        val tool = advertised(t, reserve = { reserved++; true }, record = reports::add).single()
        val error = searchError("max_uses_exceeded")
        val sourceBlock = searchResult("first", JsonArray(listOf(source)))
        // DeepSeek's Messages schema returns error items in an array. The equivalent
        // Anthropic error-object form must not discard an independently verified source either.
        for (errorContent in listOf(JsonArray(listOf(error)), error)) {
            t.body = searchMessage(searchUse("first"), sourceBlock,
                searchUse("second"), searchResult("second", errorContent))
            val rows = parseStudioJsonObject(tool.execute(args)).getValue("results").jsonArray
            assertEquals("https://example.test/retained", rows.single().jsonObject.toolString("url"))
        }
        assertEquals(2, reserved)
        assertEquals(List(2) { ResponsesUsage(109, 100, 6) }, reports)
        assertEquals(List(2) { "/anthropic/v1/messages" }, t.requests.map { it.url.encodedPath })
    }

    @Test fun rejectOrphanDuplicateAmbiguousAndErrorOnlyPairsWithoutAnotherSend() {
        val a = searchUse("a")
        val b = searchUse("b")
        val payload = JsonArray(listOf(source))
        val good = searchResult("a", payload)
        val over = searchError("max_uses_exceeded")
        val limit = searchResult("b", JsonArray(listOf(over)))
        val cases = listOf(
            searchMessage(a, good, b),                                 // missing result
            searchMessage(a, good, limit),                             // orphan result
            searchMessage(a, good, limit, b),                          // result before its use
            searchMessage(a, good, b, limit, limit),                   // duplicate result
            searchMessage(a, good, a, searchResult("a", over)),        // reused ID
            searchMessage(a, good, b, searchResult("b", payload)),     // two successful uses
            searchMessage(a, good, searchUse("b", "web_fetch"), limit),
            searchMessage(a, good, searchUse(""), searchResult("", over)),
            searchMessage(a, good, b, searchResult("b", searchError("unavailable"))),
            searchMessage(a, good, b, searchResult("b", JsonArray(listOf(over, source)))),
            searchMessage(a, searchResult("a", JsonArray(listOf(over)))), // never a successful empty search
            searchMessage(a, searchResult("a", JsonArray(listOf(source, over)))),
            searchMessage(a, searchResult("a", JsonArray(listOf(JsonNull)))),
        )
        val t = Transport()
        val reports = mutableListOf<ResponsesUsage>()
        val tool = advertised(t, record = reports::add).single()
        for (body in cases) {
            t.body = body
            assertThrows(body, StudioExtensionToolException::class.java) { runBlocking { tool.execute(args) } }
        }
        assertEquals(List(cases.size) { ResponsesUsage(109, 100, 6) }, reports)
        assertEquals(List(cases.size) { "/anthropic/v1/messages" }, t.requests.map { it.url.encodedPath })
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

    @Test fun meteredSearchRoundTripsInOverallTaskWithoutOverwritingMainStats() = runBlocking {
        val main = ModelRequestKind.MAIN
        val hosted = ModelRequestKind.WEB_SEARCH
        var run = StudioRun(RunKind.MODEL, "task", ApprovalMode.AUTO).recordModelRequest(main)
            .withResponseUsage(ResponsesUsage(12, 10, 0, 3.0), main)
        val t = Transport()
        val tool = advertised(t, reserve = { run = run.recordModelRequest(hosted); true },
            record = { run = run.withResponseUsage(it, hosted) }).single()
        t.body = fixture()
        tool.execute(args)
        t.body = fixture(resultId = "unmatched")
        assertThrows(StudioExtensionToolException::class.java) { runBlocking { tool.execute(args) } }

        val restored = StudioRun.read(run.json())
        assertEquals(230L, restored.tokens) // 12 main plus 2 × (90 uncached + 4 writes + 6 reads + 9 output).
        assertEquals(3, restored.requests)
        assertEquals(StudioRequestMetrics(2, InputCache(200, 12, 2)), restored.requestMetrics[hosted])
        assertEquals(10L, restored.latestMainInputTokens)
        assertEquals(3.0, restored.latestMainTokensPerSecond!!, 0.0)
        assertEquals(List(2) { "/anthropic/v1/messages" }, t.requests.map { it.url.encodedPath })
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
