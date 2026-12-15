package dev.aah.lab

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatGptResponsesTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun switchingToAPlanKeepsSavedKeyOutOfAttachmentsAndTaskText() = runBlocking {
        val local = ChatGptFixture()
        val api = ProviderSettings(PLAN_RESOURCE, "fixture", "synthetic-local-model-marker")
        val plan = local.activation(local.login())
        val file = StudioProjectAttachment.importSnapshot("content://fixture/tree/project", "notes.md",
            "notes ${api.key}".byteInputStream(), files.root)
        assertEquals(api.key, api.keyForRedaction { error("The active key is already available") })
        val sensitive = plan.keyForRedaction { api }
        assertThrows(StudioAttachmentException::class.java) { file.checkCredential(sensitive) }
        assertEquals("notes [credential]", redactTaskText("notes ${api.key}", sensitive))
        assertEquals("", plan.keyForRedaction { null })
        assertEquals("", plan.key)
        assertEquals(0, local.inferences.get())
    }

    @Test fun differentBillingSourceNeverRestoresOrResumesHistoryAndRecordsRemainOpaque() = runBlocking {
        val local = ChatGptFixture()
        val id = local.login()
        val config = local.activation(id)
        val plan = StudioTaskScope(TaskMode.CODE, null, config.responsesUrl.toString(), config.model, id)
        val api = plan.copy(planProfile = null)
        val other = plan.copy(planProfile = "other")
        val file = File(files.root, "history.json")
        val store = StudioTaskStore(file)
        val record = StudioTaskRecord(plan, "question").complete("answer", plan)
        store.save(record)
        assertEquals("answer", store.load(plan, record.sessionId)?.reply())
        for (scope in listOf(api, other)) {
            assertNull(store.load(scope, record.sessionId))
            assertTrue(record.forNext("next", scope, false).modelHistory().isEmpty())
        }
        for (text in listOf(local.issued, local.subject, "example.invalid", "access-", "renew-", "urn:uuid:")) {
            assertFalse(text in file.readText())
        }
    }

    @Test fun standardKeyAndCustomEndpointsNeverUsePlanSerialization() {
        val original = ProviderSettings("https://example.invalid/custom", "fixture", "fixture-key")
        val body = """{"metadata":{"local":"value"},"max_output_tokens":256000}""".toByteArray()
        val request = Request.Builder().apply { configureModelRequest(original, body, emptySet()) }.build()
        assertEquals("https://example.invalid/custom/responses", request.url.toString())
        assertEquals("Bearer fixture-key", request.header("Authorization"))
        assertTrue(request.body!!.isOneShot())
        assertArrayEquals(body, Buffer().apply { request.body!!.writeTo(this) }.readByteArray())
        assertThrows(IllegalArgumentException::class.java) { ProviderSettings(PLAN_RESOURCE, "fixture", "") }
    }

    @Test fun planAllowsOnlyLocalNamespaceAndSupportedFields() {
        val original = Json.parseToJsonElement("""{
          "model":"fixture","input":[{"type":"message","role":"system","content":"rules"}],
          "tools":[{"type":"web_search"},{"type":"function","name":"approved"},
                   {"type":"function","name":"unapproved"}],
          "store":true,"stream":false,"max_output_tokens":1,"metadata":{"x":"y"},"background":true,
          "service_tier":"priority","top_p":1,"prompt_cache_retention":"24h","user":"someone"
        }""").jsonObject
        val wire = Json.parseToJsonElement(chatGptRequest(original, "fixture", setOf("approved"))).jsonObject
        assertEquals(setOf("model", "input", "tools", "store", "stream"), wire.keys)
        assertEquals(JsonPrimitive("developer"), wire["input"]!!.jsonArray.single().jsonObject["role"])
        val group = wire.getValue("tools").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("approved"), group["tools"]!!.jsonArray.single().jsonObject["name"])
        for (bad in listOf("""{"type":"function_call","name":"unapproved"}""",
            """{"type":"function_call","name":"approved","namespace":"another"}""", """{"type":"additional_tools"}""")) {
            val replay = JsonObject(original + ("input" to JsonArray(listOf(Json.parseToJsonElement(bad)))))
            assertThrows(IllegalArgumentException::class.java) { chatGptRequest(replay, "fixture", setOf("approved")) }
        }
    }

    @Test fun rejectsForeignNamespacesAndKeepsStreamFailuresFreeOfProviderText() {
        val names = setOf("read_file")
        fun read(event: String, tools: Set<String> = PlanTools(names)) =
            readResponsesEvents(Buffer().writeUtf8("data: $event\n\n"), tools, 8192) {}
        val item = """{"type":"function_call","name":"read_file","namespace":"aah_studio"}"""
        val ok = """{"type":"response.completed","response":{"output":[$item]}}"""
        assertEquals(JsonPrimitive("read_file"), read(ok).single().jsonObject["name"])
        assertThrows(ResponsesStreamException::class.java) { read(ok, names) }
        assertThrows(ResponsesStreamException::class.java) { read(ok.replace("aah_studio", "other")) }
        assertThrows(ResponsesStreamException::class.java) { read(ok.replace("read_file", "unapproved")) }
        assertThrows(ResponsesStreamException::class.java) { read(ok.replace("\"aah_studio\"", "null")) }
        val failure = assertThrows(PlanFailure::class.java) {
            read("""{"type":"response.failed","response":{"error":{"code":"subscription_sharing_usage_limit_exceeded",
                "message":"sensitive-provider-detail"}}}""".replace("\n", ""))
        }
        assertTrue("限额" in failure.message.orEmpty())
        assertFalse("sensitive-provider-detail" in failure.message.orEmpty())
    }

    @Test fun oversizedWireBodyNeverRequestsACredential() {
        val settings = ProviderSettings(ChatGptConnection("profile", "fixture") { error("Unexpected credential") })
        val request = buildJsonObject {
            put("model", "fixture")
            put("instructions", "A".repeat(512 * 1024))
            put("input", JsonArray(emptyList()))
        }
        val limit = assertThrows(PlanFailure::class.java) {
            Request.Builder().configureModelRequest(settings, request.toString().toByteArray(), emptySet())
        }
        assertTrue(limit.tooLarge)
    }
}
