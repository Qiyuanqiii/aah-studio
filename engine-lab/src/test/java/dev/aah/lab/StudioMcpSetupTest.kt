package dev.aah.lab

import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioMcpSetupTest {
    private val endpoint = "https://catalog.example.test/mcp"
    private val token = "fixture-mcp-token"
    private val provider = ProviderSettings("https://model.example.test/v1", "fixture", "fixture-model-key")
    private val tool = """{"name":"lookup","annotations":{"readOnlyHint":true},
        "inputSchema":{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]}}"""
    private val catalog = """{"tools":[$tool]}"""

    @Test fun importsOneHttpsEndpointAndRejectsAmbiguousOrExecutablePastesWithoutEchoingInput() {
        for (source in listOf(
            "  HTTPS://CATALOG.EXAMPLE.TEST/mcp ",
            """{"url":"$endpoint"}""",
            """{"type":"streamable-http","url":"$endpoint"}""",
            """{"servers":{"name: \"quoted\"":{"url":"$endpoint","type":"http"}}}""",
            "\uFEFF" + """{"mcpServers":{"example":{"type":"http","url":"$endpoint"}}}""",
        )) assertEquals(endpoint, importMcpEndpoint(source))
        for (source in listOf(
            null, " ", "{", "[]", "x".repeat(8193), "http://catalog.example.test/mcp", "https:example.test",
            "https://user:$token@example.test", "https://@example.test", "$endpoint?key=$token", "$endpoint#$token",
            "https://example.test\\other", "$endpoint/${'$'}{TOKEN}", "$endpoint\nsecond",
            """{"url":"$endpoint","type":"sse"}""", """{"url":"$endpoint","type":null}""",
            """{"url":"$endpoint","headers":{"Authorization":"Bearer $token"}}""",
            """{"mcpServers":{"a":{"command":"example","args":[],"env":{"TOKEN":"$token"}}}}""",
            """{"servers":{"a":{"url":"$endpoint"},"b":{"url":"$endpoint"}}}""",
            """{"servers":{"a":{"url":"$endpoint"}},"inputs":[]}""",
            """{"url":"https://other.test","\u0075rl":"$endpoint"}""",
            """{"servers":{"a":{"url":"https://other.test"},"a":{"url":"$endpoint"}}}""",
        )) {
            val failure = assertThrows(IllegalArgumentException::class.java) { importMcpEndpoint(source) }
            assertFalse(token in failure.message.orEmpty())
        }
    }

    @Test fun pasteThenVerifyThenEnableUsesFreshRuntimeDiscoveryAndTheActualToolGate() = fixture { server, http ->
        val saved = StudioExtensionSettings(true, "https://old.example.test/mcp", "old-fixture")
        val setup = form(saved)
        setup.editToken("unsaved-fixture")
        setup.paste("""{"mcpServers":{"example":{"url":"$endpoint","type":"http"}}}""")
        assertEquals(endpoint, setup.target)
        assertEquals("", setup.token)
        assertFalse(setup.retainToken)
        assertFalse(setup.canRetainToken)
        setup.editToken(token)
        setup.save(false) { throw AssertionError("Unverified endpoint was saved") }
        assertFalse(setup.canSave)
        assertEquals(0, server.requestCount)

        server.enqueue(rpc(1, catalog))
        requireNotNull(setup.verify(this, http)).join()
        assertEquals(StudioMcpPreview(listOf("lookup"), false, 0), setup.preview)
        assertEquals(1, server.requestCount)
        assertRpc(server.next(), "tools/list", token)
        assertTrue(setup.canSave)
        var enabled: StudioExtensionSettings? = null
        setup.save(webEnabled = false) { enabled = it }
        val settings = requireNotNull(enabled)
        assertEquals(endpoint, settings.mcpEndpoint)
        assertEquals(token, settings.mcpToken)
        assertEquals("", setup.token)
        assertEquals(1, server.requestCount)

        val extensions = StudioExtensionTools(settings, provider, null, http)
        val approvals = mutableListOf<String>()
        var allow = true
        val dispatch = EngineSession.workflowDispatch(
            TaskMode.PROJECT, object : SampleTools {}, enableProjectScripts = false, enableGradleJobs = false,
            extensionTools = extensions.tools(), gate = ProjectToolCoordinator().actor(), log = {},
            onToolResult = { _, _, _ -> }, authorize = { name, args ->
                if (ToolApprovalPolicy.evaluate(ApprovalMode.FULL, name, args) == ApprovalDecision.ASK) {
                    approvals += name
                    if (!allow) throw ToolApprovalDenied("declined")
                }
            },
        )
        val call = parseStudioJsonObject("""{"name":"lookup","arguments":{"q":"hello"}}""")
        assertTrue(runCatching { dispatch("mcp_call_tool", call) }.exceptionOrNull() is WorkflowToolFailure)
        assertEquals(1, server.requestCount)
        server.enqueue(rpc(1, catalog))
        server.enqueue(rpc(2, """{"content":[{"type":"text","text":"answer $token"}]}"""))
        assertTrue("lookup" in dispatch("mcp_list_tools", JsonObject(emptyMap())))
        assertRpc(server.next(), "tools/list", token)
        val missing = parseStudioJsonObject("""{"name":"missing","arguments":{}}""")
        assertTrue(runCatching { dispatch("mcp_call_tool", missing) }.exceptionOrNull() is WorkflowToolFailure)
        val invalid = parseStudioJsonObject("""{"name":"lookup","arguments":{"q":1}}""")
        assertTrue(runCatching { dispatch("mcp_call_tool", invalid) }.exceptionOrNull() is WorkflowToolFailure)
        assertEquals(2, server.requestCount)
        val output = dispatch("mcp_call_tool", call)
        assertTrue("answer [credential]" in output)
        assertFalse(token in output)
        val sent = assertRpc(server.next(), "tools/call", token)
        assertEquals(call["arguments"], (sent["params"] as JsonObject)["arguments"])
        allow = false
        assertTrue(runCatching { dispatch("mcp_call_tool", call) }.exceptionOrNull() is ToolApprovalDenied)
        assertEquals(List(5) { "mcp_call_tool" }, approvals)
        extensions.close()
        assertEquals(3, server.requestCount)
    }

    @Test fun runtimeCatalogDrainsTheLastServerPageBeforeFinishing() =
        checkLastCatalogPage(firstPageSize = 1, hasPage13 = false)

    @Test fun runtimeCatalogReportsThePageLimitOnlyAfterDrainingLocalRows() =
        checkLastCatalogPage(firstPageSize = 1, hasPage13 = true)

    @Test fun runtimeCatalogStillStopsAt256ToolsEvenWithBufferedRows() =
        checkLastCatalogPage(firstPageSize = 23, hasPage13 = false)

    private fun checkLastCatalogPage(firstPageSize: Int, hasPage13: Boolean) = fixture { server, http ->
        val expected = mutableListOf<String>()
        for (page in 1..12) {
            // Make the last server page larger than one bounded model-facing response.
            val description = if (page == 12) "x".repeat(600) else "Read only"
            val rows = (1..(if (page == 12) 40 else firstPageSize)).joinToString(",") { i ->
                val name = "p${page}_tool$i"
                expected += name
                """{"name":"$name","description":"$description","inputSchema":{"type":"object"}}"""
            }
            val next = if (page < 12 || hasPage13) ""","nextCursor":"p${page + 1}"""" else ""
            server.enqueue(rpc(page, """{"tools":[$rows]$next}"""))
        }
        server.enqueue(MockResponse().setResponseCode(400)) // An accidental thirteenth fetch must fail promptly.
        val extensions = StudioExtensionTools(StudioExtensionSettings(mcpEndpoint = endpoint), provider, null, http)
        val list = extensions.tools().single { it.name == "mcp_list_tools" }
        val names = mutableListOf<String>()
        var cursor: String? = null
        var responses = 0
        do {
            assertTrue(++responses <= 30)
            val args = buildJsonObject { cursor?.let { put("cursor", it) } }
            val result = parseStudioJsonObject(list.execute(args))
            names += (result.getValue("tools") as JsonArray).map { requireNotNull((it as JsonObject).toolString("name")) }
            cursor = result.toolString("next_cursor")
            val truncated = hasPage13 || expected.size > 256
            assertEquals(if (cursor == null && truncated) JsonPrimitive(true) else null, result["truncated"])
        } while (cursor != null)
        assertEquals(expected.take(256), names)
        assertEquals(12, server.requestCount)
        for (page in 1..12) {
            val params = assertRpc(server.next(), "tools/list", null).getValue("params") as JsonObject
            assertEquals(if (page == 1) null else "p$page", params.toolString("cursor"))
        }
        extensions.close()
    }

    @Test fun errorsStayLocalAndRetryCanOnlySaveTheExactVerifiedDraft() = fixture { server, http ->
        val saved = StudioExtensionSettings(false, "https://old.example.test/mcp", "original-fixture")
        val setup = form(saved)
        setup.paste("""{"url":"$endpoint","headers":{"key":"$token"}}""")
        assertEquals(saved.mcpEndpoint, setup.endpoint)
        assertFalse(token in requireNotNull(setup.error))
        setup.editEndpoint(endpoint)
        setup.editToken("not valid")
        assertNull(setup.verify(this, http))
        assertEquals(0, server.requestCount)
        setup.editToken(token)
        for (response in listOf(
            MockResponse().setResponseCode(401).setBody(token),
            MockResponse().setResponseCode(307).setHeader("Location", "https://other.example.test/"),
            rpc(7, catalog), rpc(1, """{"tools":[]}"""),
            rpc(1, """{"tools":[{"name":"none","inputSchema":{"type":"string"}}]}"""),
        )) {
            server.enqueue(response)
            requireNotNull(setup.verify(this, http)).join()
            assertRpc(server.next(), "tools/list", token)
            assertFalse(setup.canSave)
            assertNull(setup.preview)
            assertFalse(token in requireNotNull(setup.error))
            setup.save(true) { throw AssertionError("Verification failure replaced the active settings") }
        }
        assertEquals(5, server.requestCount)
        server.enqueue(rpc(1, catalog))
        requireNotNull(setup.verify(this, http)).join()
        assertTrue(setup.canSave)
        setup.editToken("another-fixture")
        assertFalse(setup.canSave)
        assertNull(setup.preview)
        setup.restore()
        assertEquals(saved.mcpEndpoint, setup.endpoint)
        assertTrue(setup.retainToken)
        setup.toggleRetainToken()
        assertFalse(setup.canSave)
        setup.toggleRetainToken()
        setup.save(true) { assertEquals(saved.mcpToken, it.mcpToken); assertTrue(it.webEnabled) }
        setup.editEndpoint("")
        setup.save(false) { assertNull(it.mcpUrl); assertEquals("", it.mcpToken) }
        assertEquals(6, server.requestCount)
    }

    @Test fun boundedPreviewSkipsUnsupportedDefinitionsAndNeverShowsServerInstructionsOrSecrets() = fixture { server, http ->
        val setup = form()
        setup.paste(endpoint)
        setup.editToken(token)
        server.enqueue(rpc(1, """{"tools":[{"name":"$token","inputSchema":{"type":"object"}},
            {"name":"bad\u202ename","inputSchema":{"type":"object"}}],"nextCursor":"hidden-cursor"}"""))
        val rows = (1..9).joinToString(",") {
            """{"name":"item-$it","description":"server instructions $token","inputSchema":{"type":"object"}}"""
        }
        server.enqueue(rpc(2, """{"tools":[$rows],"nextCursor":"private-cursor"}"""))
        requireNotNull(setup.verify(this, http)).join()
        assertEquals(StudioMcpPreview((1..8).map { "item-$it" }, true, 2), setup.preview)
        assertEquals(2, server.requestCount)
        setup.editEndpoint("https://other.example.test/mcp")
        assertFalse(setup.canSave)
        assertEquals("", setup.token)
        assertNull(setup.preview)
    }

    @Test fun legacyPreviewEndsItsPrivateSessionAndStopsAfterThreePages() = fixture { server, http ->
        val setup = form()
        setup.paste(endpoint)
        server.enqueue(MockResponse().setResponseCode(400))
        server.enqueue(rpc(2, """{"protocolVersion":"2025-06-18","capabilities":{"tools":{}}}""")
            .setHeader("Mcp-Session-Id", "preview-session"))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(rpc(3, """{"tools":[],"nextCursor":"cursor-a"}"""))
        server.enqueue(rpc(4, """{"tools":[],"nextCursor":"cursor-b"}"""))
        server.enqueue(rpc(5, """{"tools":[$tool],"nextCursor":"cursor-c"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        requireNotNull(setup.verify(this, http)).join()
        assertEquals(StudioMcpPreview(listOf("lookup"), true, 0), setup.preview)
        assertEquals(7, server.requestCount)
        for (method in listOf("tools/list", "initialize", "notifications/initialized", "tools/list", "tools/list", "tools/list")) {
            assertRpc(server.next(), method, null)
        }
        val close = server.next()
        assertEquals("DELETE", close.method)
        assertEquals("preview-session", close.getHeader("Mcp-Session-Id"))
    }

    @Test fun saveFailureCanRetryButCannotSendOrCommitAnUnverifiedAddress() = fixture { server, http ->
        var address = ""
        val setup = StudioMcpSetup(StudioExtensionSettings(), { address }, { address = it })
        setup.paste(endpoint)
        setup.editToken(token)
        server.enqueue(rpc(1, catalog))
        requireNotNull(setup.verify(this, http)).join()
        setup.save(false) { throw java.io.IOException("fixture failure: $token") }
        assertFalse(token in requireNotNull(setup.error))
        assertTrue(setup.canSave)
        address = "https://different.example.test/"
        assertFalse(setup.canSave)
        setup.save(false) { throw AssertionError("Saved stale verification") }
        address = endpoint
        var saved: StudioExtensionSettings? = null
        setup.save(true) { saved = it }
        assertEquals(token, requireNotNull(saved).mcpToken)
        assertTrue(requireNotNull(saved).webEnabled)
        assertEquals(1, server.requestCount)
    }

    @Test fun cancelStopsPendingDiscoveryAndDoesNotResurrectAnOldPreview() = fixture { server, http ->
        val setup = form()
        setup.paste(endpoint)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val pending = requireNotNull(setup.verify(this, http))
        assertNull(setup.verify(this, http))
        assertRpc(withContext(Dispatchers.IO) { server.next() }, "tools/list", null)
        setup.cancel()
        withTimeout(3000) { pending.join() }
        assertFalse(setup.checking)
        assertFalse(setup.canSave)
        assertNull(setup.preview)
        server.enqueue(rpc(1, catalog))
        requireNotNull(setup.verify(this, http)).join()
        assertTrue(setup.canSave)
        assertEquals(2, server.requestCount)
    }

    @Test fun remoteExecutionAlwaysAsksAndShowsBoundedArgumentsWithoutLeakingCredentials() {
        val settings = StudioExtensionSettings(false, endpoint, token)
        val args = buildJsonObject {
            put("name", "lookup")
            put("arguments", buildJsonObject {
                put("q", "a".repeat(900) + "\u202e" + token)
                put("second", provider.key)
                put("header", "Bearer other-fixture")
                put("last", "still visible")
            })
        }
        for (mode in ApprovalMode.entries) {
            assertEquals(ApprovalDecision.ASK, ToolApprovalPolicy.evaluate(mode, "mcp_call_tool", args))
            assertEquals(if (mode == ApprovalMode.FULL) ApprovalDecision.ALLOW else ApprovalDecision.ASK,
                ToolApprovalPolicy.evaluate(mode, "mcp_list_tools", JsonObject(emptyMap())))
        }
        val details = settings.mcpApprovalDetails(args, provider.key).joinToString()
        assertTrue("still visible" in details && endpoint in details && "lookup" in details)
        assertFalse(token in details || provider.key in details || "other-fixture" in details || '\u202e' in details)
        assertThrows(StudioExtensionToolException::class.java) {
            settings.mcpApprovalDetails(buildJsonObject {
                put("arguments", buildJsonObject { put("q", "中".repeat(6000)) })
            }, provider.key)
        }
    }

    private fun form(current: StudioExtensionSettings = StudioExtensionSettings()): StudioMcpSetup {
        var address = current.mcpEndpoint
        return StudioMcpSetup(current, { address }, { address = it })
    }

    private fun fixture(test: suspend CoroutineScope.(MockWebServer, OkHttpClient) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            // Only the test fixture redirects this synthetic HTTPS URL to a loopback socket.
            val http = studioToolHttp.newBuilder().proxy(Proxy.NO_PROXY).addInterceptor { chain ->
                val request = chain.request()
                check(request.url.toString() == endpoint)
                chain.proceed(request.newBuilder().url("http://127.0.0.1:${server.port}/mcp").build())
            }.build()
            test(server, http)
        }
    }

    private fun rpc(id: Int, result: String) = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"jsonrpc":"2.0","id":$id,"result":$result}""")

    private fun MockWebServer.next() = requireNotNull(takeRequest(5, TimeUnit.SECONDS))

    private fun assertRpc(request: RecordedRequest, method: String, secret: String?): JsonObject {
        assertEquals("POST", request.method)
        assertEquals("/mcp", request.path)
        assertEquals(secret?.let { "Bearer $it" }, request.getHeader("Authorization"))
        val body = request.body.readUtf8()
        assertFalse(token in body || provider.key in body)
        return parseStudioJsonObject(body).also { assertEquals(method, it.toolString("method")) }
    }
}
