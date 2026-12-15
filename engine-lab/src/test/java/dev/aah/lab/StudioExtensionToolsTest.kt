package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioExtensionToolsTest {
    @Test fun webToolsRequireOptInAndDirectDeepSeek() {
        val native = ProviderSettings("https://api.deepseek.com/v1", "deepseek-flash", "fixture-key")
        val proxied = ProviderSettings("https://api.deepseek.com.example.test", "deepseek-flash", "fixture-key")
        val offline = listOf("list_skills", "read_skill")
        val web = StudioExtensionSettings(webEnabled = true)
        assertEquals(offline, StudioExtensionTools(StudioExtensionSettings(), native, null).tools().map { it.name })
        assertEquals(offline, StudioExtensionTools(web, proxied, null).tools().map { it.name })
        assertEquals(listOf("web_search", "web_fetch") + offline, StudioExtensionTools(web, native, null).tools().map { it.name })
        assertThrows(IllegalArgumentException::class.java) { StudioExtensionSettings(mcpEndpoint = "http://mcp.example.test") }
        assertThrows(IllegalArgumentException::class.java) { StudioExtensionSettings(mcpEndpoint = "https://alice:password@example.test/mcp") }
    }

    @Test fun webRequestsUseTheOfficialEndpointsAndReturnBoundedJson() = runBlocking {
        val key = "fixture-web-key"
        val paths = mutableListOf<String>()
        val web = StudioWebTools(key, testHttp { request ->
            assertEquals("api.deepseek.com", request.url.host)
            assertEquals("POST", request.method)
            assertEquals("Bearer $key", request.header("Authorization"))
            paths += request.url.encodedPath
            val body = request.json()
            if (request.url.encodedPath.endsWith("/search")) {
                assertEquals("Jetpack Compose", body.toolString("query"))
                assertEquals(JsonPrimitive(1), body["count"])
                request.response("""{"results":[{"url":"https://example.test/result","title":"Example","summary":"Compose guide"}]}""")
            } else {
                assertEquals("https://example.test/page", body.toolString("url"))
                request.response(buildJsonObject {
                    put("title", "Test")
                    put("content", "# Article\n$key\n" + "\"📖".repeat(9500))
                }.toString())
            }
        })
        val search = parseStudioJsonObject(web.search("Jetpack Compose", 1))
        assertEquals("https://example.test/result", ((search["results"] as JsonArray).single() as JsonObject).toolString("url"))
        val fetched = web.fetch("https://example.test/page")
        assertTrue(fetched.length < 16 * 1024)
        assertFalse(key in fetched)
        assertEquals(JsonPrimitive(true), parseStudioJsonObject(fetched)["truncated"])
        assertThrows(IllegalArgumentException::class.java) { runBlocking { web.fetch("https://alice:pass@example.test/page") } }
        assertEquals(listOf("/v1/tools/search", "/v1/tools/fetch"), paths)
    }

    @Test fun modernMcpUsesStreamableHttpAndRejectsInvalidArgumentsBeforeTheNetwork() = runBlocking {
        val methods = mutableListOf<String>()
        val endpoint = "https://mcp.example.test/tools".toHttpUrl()
        val token = "fixture-mcp-secret"
        val client = StudioMcpClient(endpoint, token, testHttp { request ->
            assertEquals(endpoint, request.url)
            assertEquals("Bearer $token", request.header("Authorization"))
            assertEquals("2026-07-28", request.header("MCP-Protocol-Version"))
            assertTrue(requireNotNull(request.body).isOneShot())
            val rpc = request.json()
            val method = requireNotNull(rpc.toolString("method"))
            methods += method
            val metadata = ((rpc["params"] as JsonObject)["_meta"] as JsonObject)
            assertEquals("2026-07-28", metadata.toolString("io.modelcontextprotocol/protocolVersion"))
            assertEquals(method, request.header("Mcp-Method"))
            if (method == "tools/list") {
                request.rpcResponse(rpc, parseStudioJsonObject("""{
                  "tools":[
                    {"name":"lookup","description":"Find item","inputSchema":{
                      "type":"object","additionalProperties":false,
                      "properties":{"region":{"type":"string","x-mcp-header":"Region"},"coordinates":{"${'$'}ref":"#/${'$'}defs/pair"}},
                      "required":["region","coordinates"],"${'$'}defs":{"pair":{"type":"array","items":{"type":"integer","minimum":0},"minItems":2,"maxItems":2}}
                    }},
                    {"name":"unsupported","inputSchema":{"type":"object","properties":{"id":{"${'$'}ref":"https://external.test/schema"}}}}
                  ]
                }"""))
            } else {
                assertEquals("lookup", request.header("Mcp-Name"))
                assertEquals(encodeMcpHeader(" 香港 "), request.header("Mcp-Param-Region"))
                val result = """{"jsonrpc":"2.0","id":${rpc["id"]},"result":{"resultType":"complete","content":[{"type":"text","text":"Found $token"}]}}"""
                val event = "\uFEFFid: 42\r\ndata:\r\n\r\n: heartbeat\r\n\r\nevent: message\r\ndata: $result\r\n\r\n"
                request.response(event, media = "text/event-stream")
            }
        })
        val catalog = parseStudioJsonObject(client.listTools(null))
        assertEquals(JsonPrimitive(1), catalog["skipped"])
        assertEquals("lookup", ((catalog["tools"] as JsonArray).single() as JsonObject).toolString("name"))
        assertThrows(StudioExtensionToolException::class.java) {
            runBlocking { client.callTool("lookup", parseStudioJsonObject("""{"region":"asia","coordinates":[4,-1]}""")) }
        }
        assertThrows(StudioExtensionToolException::class.java) { runBlocking { client.listTools("model-authored-cursor") } }
        val result = client.callTool("lookup", parseStudioJsonObject("""{"region":" 香港 ","coordinates":[4,7]}"""))
        assertFalse(token in result)
        assertEquals(JsonArray(listOf(JsonPrimitive("Found [credential]"))), parseStudioJsonObject(result)["content"])
        client.close()
        assertEquals(listOf("tools/list", "tools/call"), methods)
    }

    @Test fun legacyMcpNegotiatesAndReleasesSessionAndKeepsServerCursorsPrivate() = runBlocking {
        val calls = mutableListOf<String>()
        val client = StudioMcpClient("https://mcp.example.test/mcp".toHttpUrl(), "", testHttp { request ->
            assertNull(request.header("Authorization"))
            if (request.method == "DELETE") {
                assertEquals("fixture-session", request.header("Mcp-Session-Id"))
                calls += "DELETE"
                return@testHttp request.response("", 204)
            }
            val rpc = request.json()
            val method = requireNotNull(rpc.toolString("method"))
            calls += method
            when {
                request.header("Mcp-Method") == "tools/list" -> request.response("Legacy server", 400, "text/plain")
                method == "initialize" -> {
                    assertNull(request.header("Mcp-Session-Id"))
                    request.rpcResponse(rpc, parseStudioJsonObject("""{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"fixture","version":"1"}}"""))
                        .newBuilder().header("Mcp-Session-Id", "fixture-session").build()
                }
                else -> {
                    assertEquals("2025-06-18", request.header("MCP-Protocol-Version"))
                    assertEquals("fixture-session", request.header("Mcp-Session-Id"))
                    val cursor = (rpc["params"] as? JsonObject)?.toolString("cursor")
                    if (method == "notifications/initialized") request.response("", 202)
                    else if (cursor == null) request.rpcResponse(rpc, parseStudioJsonObject("""{"tools":[],"nextCursor":"server-secret-cursor"}"""))
                    else {
                        assertEquals("server-secret-cursor", cursor)
                        request.rpcResponse(rpc, parseStudioJsonObject("""{"tools":[]}"""))
                    }
                }
            }
        })
        val cursor = requireNotNull(parseStudioJsonObject(client.listTools(null)).toolString("next_cursor"))
        assertNotEquals("server-secret-cursor", cursor)
        assertNull(parseStudioJsonObject(client.listTools(cursor)).toolString("next_cursor"))
        client.close()
        assertEquals(listOf("tools/list", "initialize", "notifications/initialized", "tools/list", "tools/list", "DELETE"), calls)
    }

    @Test fun skillMetadataUsesSafeYamlAndMatchesTheProjectDirectory() {
        val text = "\uFEFF---\r\nname: build-guide\r\ndescription: >-\r\n  Build the module.\r\n  Check the tests.\r\n---\r\n# Instructions"
        assertEquals("Build the module. Check the tests.", studioSkillDescription(text, "build-guide"))
        assertNull(studioSkillDescription(text, "other-guide"))
        assertNull(studioSkillDescription("---\nname: build-guide\ndescription: !!java.net.URL [example]\n---", "build-guide"))
        assertFalse(validStudioSkillName("../build-guide"))
    }

    private fun testHttp(answer: (Request) -> Response): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { answer(it.request()) }
        .build()

    private fun Request.json(): JsonObject = parseStudioJsonObject(Buffer().apply { requireNotNull(body).writeTo(this) }.readUtf8())

    private fun Request.response(json: String, status: Int = 200, media: String = "application/json") = Response.Builder()
        .request(this).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
        .body(json.toResponseBody(media.toMediaType())).build()

    private fun Request.rpcResponse(request: JsonObject, result: JsonObject) = response(buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", requireNotNull(request["id"]))
        put("result", result)
    }.toString())
}
