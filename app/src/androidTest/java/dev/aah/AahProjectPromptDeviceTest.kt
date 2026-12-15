package dev.aah

import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.AgentEngineKind
import dev.aah.lab.AgentExtensionTool
import dev.aah.lab.EngineSession
import dev.aah.lab.ProviderSettings
import dev.aah.lab.SampleTools
import dev.aah.lab.TaskMode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Capture the real request before transport. No model, saved credentials, project or device actions. */
class AahProjectPromptDeviceTest {
    @Test fun privateReadOnlyAndToolFreeHostInstructionsStayScoped() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = ProviderSettings("https://fixture.invalid/v1", "replay", "test-only")
        suspend fun request(tools: Set<String>, runtime: String?): String {
            val captured = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val buffer = Buffer()
                requireNotNull(chain.request().body).writeTo(buffer)
                captured.add(JSONObject(buffer.readUtf8()).getString("instructions"))
                eventStream(chain.request(), answer(), 1)
            }.build()
            ProjectRecoveryTools.measuredProvider(settings, TaskMode.CODE, tools, client, 1) {}.use { connection ->
                val result = EngineSession(app, AgentEngineKind.KOTLIN).run(
                    tools = object : SampleTools {}, workspace = app.cacheDir, provider = connection, model = settings.model,
                    task = "inspect", restrictedTools = tools, runtimeInstructions = runtime, log = {},
                    authorizeTool = { _, _ -> error("Unexpected authorization") },
                )
                assertEquals("done", result.message)
            }
            return captured.single()
        }
        val readOnly = request(setOf("read_file"), null)
        assertTrue("private Kotlin" in readOnly)
        assertFalse("write_file" in readOnly || "compile_test" in readOnly || "patch_source" in readOnly)
        assertTrue("No tools are available" in request(emptySet(), null))
        assertEquals("host_summary_only", request(emptySet(), "host_summary_only"))
    }

    private fun answer() = JSONObject().put("type", "message").put("id", "msg_1").put("role", "assistant")
        .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", "done")))

    @Test fun filteredExtensionsReachTheDeveloperMessageButTheirDataDoesNot() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val enabled = setOf("list_skills", "read_skill", "gradle_start_job", "gradle_job_status")
        val schema = Json.parseToJsonElement("""{"type":"object","properties":{},"additionalProperties":false}""").jsonObject
        val extensions = listOf("list_skills", "read_skill", "mcp_call_tool", "mcp_list_tools", "plan_development").map { name ->
            AgentExtensionTool(name, "description_marker", schema) {
                check(name == "list_skills")
                "catalog_marker"
            }
        }
        val settings = ProviderSettings("https://fixture.invalid/v1", "replay", "test-only")
        val requests = mutableListOf<JSONObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = Buffer()
            requireNotNull(chain.request().body).writeTo(buffer)
            requests.add(JSONObject(buffer.readUtf8()))
            val item = if (requests.size == 1) {
                JSONObject().put("type", "function_call").put("id", "fc_1").put("call_id", "call_1")
                    .put("name", "list_skills").put("arguments", "{}")
            } else answer()
            eventStream(chain.request(), item, requests.size)
        }.build()
        ProjectRecoveryTools.measuredProvider(settings, TaskMode.PROJECT, enabled, client, 2) {}.use { connection ->
            val result = EngineSession(app, AgentEngineKind.KOTLIN).run(
                tools = object : SampleTools {}, workspace = app.cacheDir, provider = connection, model = settings.model,
                mode = TaskMode.PROJECT, task = "user_marker", projectInstructions = "repo_marker",
                restrictedTools = enabled, enableGradleJobs = true, extensionTools = extensions,
                runtimeInstructions = "host_marker", log = {}, authorizeTool = { name, _ -> assertEquals("list_skills", name) },
            )
            assertEquals("done", result.message)
        }
        assertEquals(2, requests.size)
        requests.forEachIndexed { round, request ->
            val offered = request.getJSONArray("tools")
            assertEquals(enabled, (0 until offered.length()).map { offered.getJSONObject(it).getString("name") }.toSet())
            val input = request.getJSONArray("input")
            val items = (0 until input.length()).map(input::getJSONObject)
            val rules = items.filter { it.optString("role") == "developer" }.joinToString()
            val user = items.single { it.optString("role") == "user" }.toString()
            assertTrue("host_marker" in rules && "list_skills then read_skill" in rules && "gradle_job_status" in rules)
            for (hidden in listOf("mcp_call_tool", "mcp_list_tools", "plan_development", "build_apk", "gradle_job_log",
                "description_marker", "catalog_marker", "user_marker", "repo_marker")) assertFalse(hidden in rules)
            assertTrue("user_marker" in user && "repo_marker" in user)
            assertEquals(round == 1, "catalog_marker" in input.toString())
        }
    }
}
