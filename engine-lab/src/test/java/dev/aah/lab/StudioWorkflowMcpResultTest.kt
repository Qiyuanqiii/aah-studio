package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class StudioWorkflowMcpResultTest {
    private val token = "fixture-private-marker"
    private fun text(value: String) = buildJsonObject { put("type", "text"); put("text", value) }
    private fun result(data: JsonObject?, vararg parts: JsonObject) = buildJsonObject {
        data?.let { put("structuredContent", it) }; put("content", JsonArray(parts.toList()))
    }

    // Exercise tools/list and tools/call over the real JSON-RPC/OkHttp codec without an external service.
    private fun verify(result: JsonObject, check: (direct: JsonObject, nested: JsonObject) -> Unit) = runBlocking {
        val spec = buildJsonObject {
            put("name", "lookup")
            put("inputSchema", buildJsonObject { put("type", "object") })
        }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val envelope = Json.parseToJsonElement(Buffer().apply { chain.request().body!!.writeTo(this) }.readUtf8()).jsonObject
            val reply = when (envelope.getValue("method").jsonPrimitive.content) {
                "tools/list" -> buildJsonObject { put("tools", JsonArray(listOf(spec))) }
                "tools/call" -> result
                else -> error("unexpected request")
            }
            val rpc = buildJsonObject { put("jsonrpc", "2.0"); put("id", envelope.getValue("id")); put("result", reply) }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(rpc.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = StudioMcpClient("https://mcp.invalid/".toHttpUrl(), token, http)
        try {
            client.listTools(null)
            val args = buildJsonObject { put("name", "lookup"); put("arguments", JsonObject(emptyMap())) }
            val call = client.tools().single { it.name == "mcp_call_tool" }
            val direct = Json.parseToJsonElement(call.execute(args)).jsonObject
            var outer: JsonObject? = null
            runStudioWorkflow("fixture", setOf(call.name), { _, parameters -> call.execute(parameters) }) { _, stage ->
                if (stage.getValue("stage").jsonPrimitive.int == 0) buildJsonObject {
                    put("calls", JsonArray(listOf(buildJsonObject { put("name", call.name); put("arguments", args) })))
                }.toString() else {
                    outer = stage.getValue("results").jsonArray.single().jsonObject
                    """{"done":true}"""
                }
            }
            val receipt = checkNotNull(outer)
            assertEquals(JsonPrimitive(true), receipt["success"])
            val payload = receipt.getValue("text").jsonPrimitive.content
            val inner = Json.parseToJsonElement(payload).jsonObject
            assertEquals("A formatter must fit a complete JSON result before the generic outer text cut",
                JsonPrimitive(false), receipt["truncated"])
            assertTrue(payload.workflowStringBytes() <= MAX_PROJECT_RESULT_BYTES)
            assertFalse(token in payload)
            check(direct, inner)
        } finally { client.close(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }
    }

    @Test fun preservesMeaningfulTextPrefixAndAllReceiptMetadataForWideEscapedOutput() {
        val original = "问🧪\\\"\t\n".repeat(1200) + token
        val structured = buildJsonObject { put("total", 9) }
        val image = buildJsonObject { put("type", "image"); put("data", "fixture") }
        verify(result(structured, image, text(original), text("after"))) { direct, nested ->
            val received = nested.getValue("content").jsonArray.single().jsonPrimitive.content
            assertTrue(received.isNotEmpty() && original.startsWith(received))
            assertTrue(received.length < direct.getValue("content").jsonArray.first().jsonPrimitive.content.length)
            assertTrue(Charsets.UTF_8.newEncoder().canEncode(received))
            assertEquals(structured, nested["structured_content"])
            assertEquals(JsonPrimitive(1), nested["omitted_content_items"])
            assertEquals(JsonPrimitive(true), nested["truncated"])
            assertEquals(JsonPrimitive(true), nested["untrusted"])
        }
    }

    @Test fun oversizedStructuredResultIsOmittedWholeWithoutSwallowingReadableFallback() {
        val data = buildJsonObject { put("records", "档".repeat(6000)) }
        verify(result(data, text("fallback " + token))) { direct, nested ->
            assertEquals(data, direct["structured_content"])
            assertFalse("structured_content" in nested)
            assertEquals(JsonPrimitive(true), nested["structured_content_omitted"])
            assertEquals(JsonPrimitive(true), nested["truncated"])
            assertEquals(JsonPrimitive(true), nested["untrusted"])
            assertEquals(JsonPrimitive("fallback [credential]"), nested.getValue("content").jsonArray.single())
        }
    }

    @Test fun droppingStructuredDataLetsTheWorkflowUseTheSpaceForItsTextFallback() {
        val data = buildJsonObject { put("records", "档".repeat(8000)) }
        val fallback = "Detailed text " + "x".repeat(13_000)
        verify(result(data, text(fallback))) { direct, nested ->
            assertEquals(data, direct["structured_content"])
            assertEquals(JsonPrimitive(true), nested["structured_content_omitted"])
            val retained = nested.getValue("content").jsonArray.single().jsonPrimitive.content
            assertTrue(retained.length > 11_000 && fallback.startsWith(retained))
            assertTrue(retained.length > direct.getValue("content").jsonArray.single().jsonPrimitive.content.length)
        }
    }

    @Test fun orderedRowsAccountForEveryCommaAndUseTheAvailableSpace() {
        val rows = (0 until 900).map { "第${it}条🧪🧪" }
        verify(result(null, *rows.map(::text).toTypedArray())) { direct, nested ->
            assertEquals(rows.size, direct.getValue("content").jsonArray.size)
            val kept = nested.getValue("content").jsonArray.map { it.jsonPrimitive.content }
            assertTrue(kept.size in 2 until rows.size)
            assertEquals(rows.take(kept.lastIndex), kept.dropLast(1))
            assertTrue(kept.last().isNotEmpty() && rows[kept.lastIndex].startsWith(kept.last()))
            assertTrue(Charsets.UTF_8.newEncoder().canEncode(kept.last()))
            assertTrue(MAX_PROJECT_RESULT_BYTES - nested.toString().workflowStringBytes() < 20)
        }
    }

    @Test fun structuredOnlyOmissionNeverPretendsThatAnEmptyArrayIsTheWholeAnswer() {
        val data = buildJsonObject { put("records", "档".repeat(6000)) }
        verify(result(data)) { direct, nested ->
            assertEquals(data, direct["structured_content"])
            assertEquals(JsonArray(emptyList()), nested["content"])
            assertEquals(JsonPrimitive(true), nested["structured_content_omitted"])
            assertEquals(JsonPrimitive(true), nested["truncated"])
            assertEquals(JsonPrimitive(true), nested["untrusted"])
        }
    }

    @Test fun plainSmallResultIsByteEquivalentAcrossDirectAndWorkflowPaths() {
        verify(result(buildJsonObject { put("answer", "中文") }, text("short 🧪"))) { direct, nested ->
            assertEquals(direct.toString(), nested.toString())
            assertFalse("truncated" in nested)
        }
    }
}
