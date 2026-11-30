package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.CodingWorkspace
import dev.aah.lab.EngineSession
import dev.aah.lab.SampleTools
import dev.aah.lab.TaskMode
import dev.aah.lab.ToolApprovalDenied
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The model responses are scripted. The Rust process, callbacks, compiler and tests are real. */
@RunWith(AndroidJUnit4::class)
class CodexProtocolDeviceTest {
    @Test fun restoresPriorTurnsAndReadReceiptsInFreshAppServerProcesses() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("codexFixture") == "true")
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val workspace = Files.createTempDirectory(app.filesDir.toPath(), "thread-fixture-").toFile()
            try {
                val token = UUID.randomUUID().toString()
                val rounds = AtomicInteger()
                val held = CompletableDeferred<Unit>()
                val reads = mutableListOf<String>()
                val tools = object : SampleTools {
                    override fun readFile(path: String): String {
                        reads.add(path)
                        return "FIXTURE_CONTENT:$path"
                    }
                }
                val taskA = "Remember TEST_PRIOR_TASK_A."
                val replyA = "TEST_PRIOR_REPLY_A"
                val taskB = "Recall the previous task and answer."
                val interruptedTask = "Read first.txt and then second.txt."
                val continuation = "Continue the interrupted task."
                val firstRead = "FIXTURE_CONTENT:first.txt"
                val secondRead = "FIXTURE_CONTENT:second.txt"
                MockWebServer().use { server ->
                    server.dispatcher = object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            if (request.path != "/responses" || request.method != "POST" ||
                                request.getHeader("Authorization") != "Bearer $token") return MockResponse().setResponseCode(403)
                            val round = rounds.incrementAndGet()
                            val input = JSONObject(request.body.readUtf8()).getJSONArray("input")
                            val items = (0 until input.length()).map(input::getJSONObject)
                            fun hasMessage(role: String, text: String) = items.any {
                                it.optString("role") == role && it.optJSONArray("content")?.optJSONObject(0)?.optString("text") == text
                            }
                            fun hasOutput(text: String) = items.any {
                                it.optString("type") == "function_call_output" && text in it.get("output").toString()
                            }
                            val item = when {
                                round == 1 && hasMessage("user", taskA) -> assistant(replyA)
                                round == 2 && hasMessage("user", taskA) && hasMessage("assistant", replyA) &&
                                    hasMessage("user", taskB) -> assistant("PRIOR_CONTEXT_PRESENT")
                                round == 3 && hasMessage("user", interruptedTask) ->
                                    functionCall(round, "read_file", JSONObject().put("path", "first.txt"))
                                round == 4 && hasOutput(firstRead) -> {
                                    held.complete(Unit)
                                    return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                                }
                                round == 5 && hasMessage("user", interruptedTask) && hasMessage("user", continuation) &&
                                    hasOutput(firstRead) -> functionCall(round, "read_file", JSONObject().put("path", "second.txt"))
                                round == 6 && hasOutput(firstRead) && hasOutput(secondRead) -> assistant("CHECKPOINT_PRESENT")
                                else -> return MockResponse().setResponseCode(400)
                            }
                            return responseStream(round, item)
                        }
                    }
                    server.start(InetAddress.getByName("127.0.0.1"), 0)
                    suspend fun execute(task: String, history: List<JsonObject> = emptyList(),
                        onResult: (String, JsonObject, JsonObject) -> Unit = { _, _, _ -> }) =
                        EngineSession(app).run("http://127.0.0.1:${server.port}", token, tools, workspace, {},
                            task = task, mode = TaskMode.PROJECT, restoredItems = history, onToolResult = onResult,
                            authorizeTool = { _, _ -> })

                    val checkpoint = File(workspace, "receipt.json")
                    withTimeout(45_000) {
                        val first = execute(taskA)
                        assertEquals(replyA, first.message)
                        assertEquals("PRIOR_CONTEXT_PRESENT", execute(taskB, listOf(
                            historyMessage("user", taskA), historyMessage("assistant", first.message),
                        )).message)

                        val interrupted = launch {
                            execute(interruptedTask) { name, args, result ->
                                val output = JSONObject(result.toString()).getJSONArray("contentItems").getJSONObject(0).getString("text")
                                val callId = "call_aah_checkpoint_0"
                                checkpoint.writeText(JSONArray().put(JSONObject().put("type", "function_call")
                                    .put("name", name).put("arguments", args.toString()).put("call_id", callId))
                                    .put(JSONObject().put("type", "function_call_output").put("call_id", callId).put("output", output)).toString())
                            }
                        }
                        held.await()
                        interrupted.cancelAndJoin()
                        val receipts = JSONArray(checkpoint.readText())
                        val history = listOf(historyMessage("user", interruptedTask)) +
                            (0 until receipts.length()).map { Json.parseToJsonElement(receipts.getJSONObject(it).toString()) as JsonObject }
                        assertEquals("CHECKPOINT_PRESENT", execute(continuation, history).message)
                    }
                }
                assertEquals(listOf("first.txt", "second.txt"), reads)
                assertEquals(6, rounds.get())
            } finally {
                workspace.deleteRecursively()
            }
        }
    }

    @Test fun executesToolCallsFromLocalResponsesFixture() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("codexFixture") == "true")
        val token = UUID.randomUUID().toString()
        val rounds = AtomicInteger()
        val calls = listOf("compile_test", "read_source", "patch_source", "compile_test")
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/responses" || request.method != "POST" ||
                    request.getHeader("Authorization") != "Bearer $token") return MockResponse().setResponseCode(403)
                val round = rounds.incrementAndGet()
                val input = JSONObject(request.body.readUtf8()).getJSONArray("input")
                if (round > 1 && (0 until input.length()).none {
                        val item = input.optJSONObject(it)
                        item?.optString("type") == "function_call_output" && item.optString("call_id") == "call_" + (round - 1)
                    }) return MockResponse().setResponseCode(400)
                val tool = calls.getOrNull(round - 1)
                val item = if (tool != null) {
                    val args = JSONObject()
                    if (tool == "patch_source") {
                        args.put("old_text", "subtotal + discount").put("new_text", "subtotal - discount")
                    }
                    functionCall(round, tool, args)
                } else {
                    JSONObject().put("type", "message").put("id", "msg_done").put("role", "assistant")
                        .put("content", JSONArray().put(JSONObject().put("type", "output_text")
                            .put("text", "Protocol fixture completed.").put("annotations", JSONArray())))
                }
                return responseStream(round, item)
            }
        }
        MockWebServer().use { server ->
            server.dispatcher = dispatcher
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            assertEquals("completed", checkRepairTurn("http://127.0.0.1:" + server.port, token))
        }
        assertEquals(5, rounds.get())
    }

    @Test fun deniedPatchNeverReachesTheWorkspace() = assertDenied(TaskMode.CODE, "patch_source") {
        JSONObject().put("old_text", "subtotal + discount").put("new_text", "subtotal - discount")
    }

    @Test fun deniedProjectWriteStopsWithoutContinuation() = assertDenied(TaskMode.PROJECT, "write_file") { source ->
        JSONObject().put("path", SOURCE_PATH).put("content", source.replace("subtotal + discount", "subtotal - discount"))
    }

    private fun assertDenied(mode: TaskMode, tool: String, arguments: (String) -> JSONObject) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("codexFixture") == "true")
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val workspace = Files.createTempDirectory(app.filesDir.toPath(), "approval-fixture-").toFile()
            try {
                val toolEvents = mutableListOf<String>()
                val tools = CodingWorkspace(app, workspace, seedCheckout = true) { toolEvents.add(it) }
                val source = File(workspace, SOURCE_PATH)
                val before = source.readBytes()
                val args = arguments(before.toString(Charsets.UTF_8))
                val token = UUID.randomUUID().toString()
                val approvals = mutableListOf<Pair<String, JsonObject>>()
                val logs = mutableListOf<String>()
                var continuationChecks = 0
                val denied = ToolApprovalDenied("Tool denied by the test")

                MockWebServer().use { server ->
                    server.dispatcher = object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            if (request.path != "/responses" || request.method != "POST" ||
                                request.getHeader("Authorization") != "Bearer $token") return MockResponse().setResponseCode(403)
                            if (server.requestCount != 1) return MockResponse().setResponseCode(400)
                            return responseStream(1, functionCall(1, tool, args))
                        }
                    }
                    server.start(InetAddress.getByName("127.0.0.1"), 0)
                    val outcome = runCatching {
                        withTimeout(45_000) {
                            EngineSession(app).run("http://127.0.0.1:${server.port}", token, tools, workspace,
                                { logs.add(it) }, authorizeTool = { name, params ->
                                    approvals.add(name to params)
                                    throw denied
                                }, task = "Edit the fixture source using $tool.", mode = mode,
                                allowTransportContinuation = { continuationChecks++; true })
                        }
                    }
                    val failure = outcome.exceptionOrNull()
                    assertTrue("Expected tool denial. Engine events: ${logs.joinToString()}. Failure: $failure", failure is ToolApprovalDenied)
                    assertEquals(denied.message, failure?.message)
                    assertEquals(listOf(tool to Json.parseToJsonElement(args.toString())), approvals)
                    assertEquals(1, server.requestCount)
                }
                assertEquals(0, continuationChecks)
                assertEquals(1, logs.count { it == "Codex 回合已开始" })
                assertTrue("Backend was called: ${toolEvents.joinToString()}", toolEvents.isEmpty())
                assertArrayEquals(before, source.readBytes())
            } finally {
                workspace.deleteRecursively()
            }
        }
    }

    private fun functionCall(round: Int, tool: String, args: JSONObject): JSONObject =
        JSONObject().put("type", "function_call").put("id", "fc_$round")
            .put("name", tool).put("arguments", args.toString()).put("call_id", "call_$round")

    private fun assistant(text: String): JSONObject = JSONObject().put("type", "message").put("id", "msg_done")
        .put("role", "assistant").put("content", JSONArray().put(JSONObject().put("type", "output_text")
            .put("text", text).put("annotations", JSONArray())))

    private fun historyMessage(role: String, text: String): JsonObject = Json.parseToJsonElement(JSONObject()
        .put("type", "message").put("role", role).put("content", JSONArray().put(JSONObject()
            .put("type", if (role == "assistant") "output_text" else "input_text").put("text", text))).toString()) as JsonObject

    private fun responseStream(round: Int, item: JSONObject): MockResponse {
        item.put("status", "completed")
        fun response(status: String, output: JSONArray) = JSONObject().put("id", "resp_$round")
            .put("object", "response").put("created_at", System.currentTimeMillis() / 1000)
            .put("model", "deepseek-flash").put("status", status).put("output", output)
        fun event(type: String, body: JSONObject) = "event: $type\ndata: ${body.put("type", type)}\n\n"
        val sse = event("response.created", JSONObject().put("response", response("in_progress", JSONArray()))) +
            event("response.output_item.added", JSONObject().put("output_index", 0)
                .put("item", JSONObject(item.toString()).put("status", "in_progress"))) +
            event("response.output_item.done", JSONObject().put("output_index", 0).put("item", item)) +
            event("response.completed", JSONObject().put("response", response("completed", JSONArray().put(item))))
        return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
    }

    private companion object {
        const val SOURCE_PATH = "src/main/java/lab/sample/Checkout.java"
    }
}
