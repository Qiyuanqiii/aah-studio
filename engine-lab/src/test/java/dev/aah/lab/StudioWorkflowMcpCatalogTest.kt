package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class StudioWorkflowMcpCatalogTest {
    private val longHelp = """在工程里寻找“页面”，输出标题、段落、"标签"和路径 C:\notes。""".repeat(8)
    private fun entry(name: String, help: String, schemaHelp: String = "查询关键词") = buildJsonObject {
        put("name", name)
        put("description", help)
        put("inputSchema", buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("q", buildJsonObject { put("type", "string"); put("description", schemaHelp) })
            })
            put("required", JsonArray(listOf(JsonPrimitive("q"))))
        })
    }

    private class Fixture(val server: MockWebServer, val client: StudioMcpClient) {
        val dispatch = EngineSession.workflowDispatch(
            TaskMode.PROJECT, object : SampleTools {}, false, false, client.tools(), ProjectToolCoordinator().actor(),
            {}, { _, _, _ -> }, authorize = { _, _ -> },
        )

        fun enqueue(id: Int, rows: List<JsonObject>, serverCursor: String? = null) {
            val response = buildJsonObject {
                put("jsonrpc", "2.0"); put("id", id)
                put("result", buildJsonObject {
                    put("tools", JsonArray(rows)); serverCursor?.let { put("nextCursor", it) }
                })
            }
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(response.toString()))
        }

        suspend fun stage(cursor: String? = null): JsonObject {
            val args = buildJsonObject { cursor?.let { put("cursor", it) } }
            val call = buildJsonObject { put("name", "mcp_list_tools"); put("arguments", args) }
            var receipt: JsonObject? = null
            runStudioWorkflow("stage", setOf("mcp_list_tools"), dispatch) { _, input ->
                if (input.getValue("stage").jsonPrimitive.int == 0) buildJsonObject {
                    put("calls", JsonArray(listOf(call)))
                }.toString() else {
                    receipt = input.getValue("results").jsonArray.single().jsonObject
                    """{"done":true}"""
                }
            }
            return checkNotNull(receipt)
        }

        suspend fun page(cursor: String? = null): JsonObject {
            val result = stage(cursor)
            assertEquals(JsonPrimitive(true), result["success"])
            assertEquals(JsonPrimitive(false), result["truncated"])
            val text = result.getValue("text").jsonPrimitive.content
            assertTrue(JsonPrimitive(text).toString().toByteArray().size - 2 <= 12 * 1024)
            return Json.parseToJsonElement(text).jsonObject.also { assertEquals(JsonPrimitive(true), it["untrusted"]) }
        }

        suspend fun direct(cursor: String? = null) = Json.parseToJsonElement(
            dispatch("mcp_list_tools", buildJsonObject { cursor?.let { put("cursor", it) } })
        ).jsonObject
    }

    private fun runFixture(check: suspend Fixture.() -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = StudioMcpClient(server.url("/mcp"), "", OkHttpClient())
            try { Fixture(server, client).check() } finally { client.close() }
        }
    }

    @Test fun workflowRetainsCompleteSchemasAndConsumesLocalPagesBeforeAnotherServerRequest() = runFixture {
        val rows = (1..24).map { entry("lookup_$it", longHelp) }
        val tail = entry("tail", "普通说明")
        enqueue(1, rows, "page-b")
        assertEquals(rows, direct().getValue("tools").jsonArray.toList())
        enqueue(2, rows, "page-b")
        enqueue(3, listOf(tail))
        val collected = mutableListOf<JsonElement>()
        var page = page()
        assertTrue(page.getValue("tools").jsonArray.size in 1 until rows.size)
        while (true) {
            val added = page.getValue("tools").jsonArray
            assertTrue(added.isNotEmpty())
            collected.addAll(added)
            if (collected.size <= rows.size) assertEquals(2, server.requestCount)
            val next = page["next_cursor"]?.jsonPrimitive?.content ?: break
            assertTrue(collected.size <= rows.size)
            page = page(next)
        }
        assertEquals(rows + tail, collected)
        assertEquals(3, server.requestCount)
    }

    @Test fun oversizedWholeSchemaHasAnActionableDirectCursorAndRemainsUndiscoveredUntilShown() = runFixture {
        val first = entry("first", "短")
        val large = entry("large", "完整模式", "使用示例数据。".repeat(760))
        val last = entry("last", "短")
        enqueue(1, listOf(first, large, last))
        val smallPage = page()
        assertEquals(listOf(first), smallPage.getValue("tools").jsonArray.toList())
        val handoff = page(smallPage.getValue("next_cursor").jsonPrimitive.content)
        assertTrue(handoff.getValue("tools").jsonArray.isEmpty())
        assertFalse("next_cursor" in handoff)
        val resume = handoff.getValue("direct_cursor").jsonPrimitive.content
        val args = buildJsonObject { put("name", "large"); put("arguments", buildJsonObject { put("q", "ordinary") }) }
        assertTrue(runCatching { dispatch("mcp_call_tool", args) }.exceptionOrNull() is WorkflowToolFailure)
        assertEquals(JsonPrimitive(false), stage(resume)["success"])
        assertEquals(1, server.requestCount)
        val recovered = direct(resume)
        assertEquals(listOf(large, last), recovered.getValue("tools").jsonArray.toList())
        assertFalse("next_cursor" in recovered)
        assertEquals(1, server.requestCount)
    }
}
