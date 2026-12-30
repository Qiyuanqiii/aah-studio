package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class StudioWebWorkflowResultsTest {
    private val mixed = "杏📖\\\"\n".repeat(4000)

    private fun client(body: JsonObject, paths: MutableList<String>) = StudioWebTools("fixture-key",
        OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            paths += r.url.encodedPath
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toString().toResponseBody()).build()
        }.build())

    private suspend fun fromWorkflow(name: String, run: suspend () -> String): JsonObject {
        var text: String? = null
        runStudioWorkflow("fixture", setOf(name), { _, _ -> run() }) { _, step ->
            if ((step["stage"] as JsonPrimitive).int == 0) {
                """{"calls":[{"name":"$name","arguments":{}}]}"""
            } else {
                val receipt = (step.getValue("results") as JsonArray).single().jsonObject
                assertEquals("the outer envelope must not slice inner JSON", JsonPrimitive(false), receipt["truncated"])
                text = receipt.toolString("text")
                """{"done":true}"""
            }
        }
        val value = checkNotNull(text)
        assertTrue(value.workflowStringBytes() <= MAX_PROJECT_RESULT_BYTES)
        return parseStudioJsonObject(value)
    }

    @Test fun fetchKeepsAnUnbrokenJsonDocumentWithEscapedMultilingualContent() = runBlocking {
        val paths = mutableListOf<String>()
        val web = client(buildJsonObject { put("title", "标题\\\""); put("content", mixed) }, paths)
        val receipt = fromWorkflow("web_fetch") { web.fetch("https://example.test/page") }
        val content = receipt.toolString("content")!!
        assertTrue(content.isNotEmpty() && mixed.startsWith(content) && !content.last().isHighSurrogate())
        assertEquals("标题\\\"", receipt.toolString("title"))
        assertEquals(JsonPrimitive(true), receipt["truncated"])
        assertEquals(JsonPrimitive(true), receipt["untrusted"])
        assertEquals(listOf("/v1/tools/fetch"), paths)
    }

    @Test fun searchKeepsOnlyWholeOrderedRowsAndAccurateTruncation() = runBlocking {
        val rows = (1..10).map { i -> buildJsonObject {
            put("title", "测试$i"); put("summary", mixed.take(800)); put("url", "https://example.test/$i")
        }}
        val paths = mutableListOf<String>()
        val web = client(buildJsonObject { put("results", JsonArray(rows)) }, paths)
        val receipt = fromWorkflow("web_search") { web.search("测试", 10) }
        val output = receipt.getValue("results").jsonArray
        assertTrue(output.size in 1..9)
        assertEquals(rows.take(output.size).map { it["url"] }, output.map { it.jsonObject["url"] })
        assertEquals(JsonPrimitive(true), receipt["truncated"])
        assertEquals(JsonPrimitive(true), receipt["untrusted"])
        assertEquals(listOf("/v1/tools/search"), paths)
    }

    @Test fun aSingleOversizedSourceDoesNotHideUsableLaterRows() = runBlocking {
        val valid = "https://example.test/ok"
        val rows = listOf("https://example.test/" + "森".repeat(5000), valid).map {
            buildJsonObject { put("url", it); put("summary", "short"); put("title", "title") }
        }
        val web = client(buildJsonObject { put("results", JsonArray(rows)) }, mutableListOf())
        val result = fromWorkflow("web_search") { web.search("trees", 2) }
        assertEquals(valid, result.getValue("results").jsonArray.single().jsonObject.toolString("url"))
        assertEquals(JsonPrimitive(true), result["truncated"])
    }

    @Test fun directFetchStillReturnsMoreTextThanItsWorkflowVersion() = runBlocking {
        val web = client(buildJsonObject { put("content", mixed) }, mutableListOf())
        val full = parseStudioJsonObject(web.fetch("https://example.test")).toolString("content")!!
        val bounded = fromWorkflow("web_fetch") { web.fetch("https://example.test") }.toolString("content")!!
        assertTrue(full.length > bounded.length && full.startsWith(bounded))
    }

    @Test fun smallReceiptsRemainIdenticalInsideAndOutsideAWorkflow() = runBlocking {
        val web = client(buildJsonObject { put("content", "a short page"); put("title", "正文") }, mutableListOf())
        assertEquals(parseStudioJsonObject(web.fetch("https://example.test")),
            fromWorkflow("web_fetch") { web.fetch("https://example.test") })
    }
}
