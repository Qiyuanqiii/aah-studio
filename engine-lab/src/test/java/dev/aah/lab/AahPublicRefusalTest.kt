package dev.aah.lab

import java.net.InetAddress
import java.net.Proxy
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AahPublicRefusalTest {
    @get:Rule val files = TemporaryFolder()
    private val note = "I can’t open that document. Please choose a file first."
    private fun refusal(text: JsonElement) = buildJsonObject {
        put("type", "refusal"); put("refusal", text)
    }
    private fun message(vararg parts: JsonObject, phase: String? = null) = buildJsonObject {
        put("type", "message"); put("status", "completed"); put("role", "assistant")
        phase?.let { put("phase", it) }
        put("content", JsonArray(parts.toList()))
    }

    @Test fun finalWireRefusalStaysTerminalWithTheOriginalPublicMessage() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getLoopbackAddress(), 0)
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            val output = listOf(aahTestCall("file", name = "read_file"),
                JsonObject(message(refusal(JsonPrimitive(note)), phase = "final_answer") + ("id" to JsonPrimitive("m"))),
                aahTestMessage("Not a result"))
            val frames = listOf(
                """{"type":"response.created","sequence_number":1,"response":{"id":"r"}}""",
                """{"type":"response.output_item.added","sequence_number":2,"output_index":1,"item":{"id":"m","type":"message","role":"assistant","status":"in_progress","content":[]}}""",
                """{"type":"response.content_part.added","sequence_number":3,"output_index":1,"item_id":"m","content_index":0,"part":{"type":"refusal","refusal":""}}""",
                """{"type":"response.refusal.delta","sequence_number":4,"output_index":1,"item_id":"m","content_index":0,"delta":"intermediate fragment"}""",
                """{"type":"response.completed","sequence_number":5,"response":{"id":"r","status":"completed","output":${JsonArray(output)}}}""",
            ).joinToString("") { "data: $it\r\n\r\n" }
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(frames, 13))
            val previewEvents = mutableListOf<StudioVisibleTextEvent>()
            val engine = AahEngine { payload ->
                check(server.requestCount == 0) { "A refusal must not be retried" }
                val preview = StudioVisibleTextPreview(1L, emptyList(), previewEvents::add)
                val request = Request.Builder().url(server.url("/responses")).post(payload.toString().toRequestBody()).build()
                client.newCall(request).execute().use { http ->
                    preview.start()
                    readResponsesEvents(requireNotNull(http.body).source(), setOf("read_file"), 128_000,
                        visibleText = preview) {}.also { preview.finish(true) }
                }
            }
            val result = engine.run(aahTestTurn(mode = TaskMode.PROJECT, repair = { error("Unexpected repair") }))
            assertEquals("refused", result.status)
            assertEquals(note, result.message)
            assertEquals(1, server.requestCount)
            assertEquals("POST", server.takeRequest().method)
            assertTrue(previewEvents.filterIsInstance<StudioVisibleTextEvent.Text>().all { it.text.isEmpty() })
            assertTrue(previewEvents.first() is StudioVisibleTextEvent.Started)
            assertEquals(StudioVisibleTextEvent.Finished(1L, true), previewEvents.last())
        }
    }

    @Test fun collectsOnlyFinalRefusalPartsInOrderAndAbandonsTheWholeBatch() = runBlocking {
        val result = AahEngine {
            JsonArray(listOf(message(refusal(JsonPrimitive("File ")), refusal(JsonPrimitive("not "))),
                aahTestMessage("unrelated"), message(refusal(JsonPrimitive("available."))),
                aahTestCall("file", name = "read_file")))
        }.run(aahTestTurn())
        assertEquals("refused", result.status)
        assertEquals("File not available.", result.message)
    }

    @Test fun retainsAPriorToolReceiptButDoesNotReplayItAfterRefusal() = runBlocking {
        val reads = mutableListOf<String>()
        val sent = mutableListOf<JsonObject>()
        val read = aahTestCall("one", name = "read_file")
        val result = AahEngine { payload ->
            sent += payload
            when (sent.size) {
                1 -> JsonArray(listOf(read))
                2 -> JsonArray(listOf(read, aahTestCall("two", name = "read_file"),
                    message(refusal(JsonPrimitive(note)))))
                else -> error("Unexpected third request")
            }
        }.run(aahTestTurn(repair = { error("Unexpected repair") }) { name, _ ->
            reads += name
            buildJsonObject {
                put("success", true)
                put("contentItems", buildJsonArray { add(buildJsonObject { put("text", "sample document") }) })
            }
        })
        assertEquals(RunResult("refused", note), result)
        assertEquals(listOf("read_file"), reads)
        assertEquals(1, sent.last().getValue("input").jsonArray.count {
            it.jsonObject["type"] == JsonPrimitive("function_call_output")
        })
    }

    @Test fun terminalRefusalDoesNotPublishOrAppendUnrelatedFields() = runBlocking {
        var published = false
        val visible = JsonObject(refusal(JsonPrimitive(note)) + ("text" to JsonPrimitive("unrelated field")))
        val result = AahEngine.withTransport {
            AahResponse(JsonArray(listOf(buildJsonObject {
                put("type", "reasoning")
                put("content", buildJsonArray { add(buildJsonObject { put("type", "reasoning_text"); put("text", "fixture") }) })
            }, message(visible))), publicSummaryRequested = true, publishPublicSummary = { published = true })
        }.run(aahTestTurn())
        assertEquals(RunResult("refused", note), result)
        assertFalse(published)
    }

    @Test fun anExplicitEmptyRefusalDoesNotExecuteCallsOrEchoOrdinaryOutput() = runBlocking {
        val result = AahEngine { JsonArray(listOf(aahTestMessage("not a completed task"), aahTestCall("one"),
            message(refusal(JsonPrimitive(" "))))) }.run(aahTestTurn())
        assertEquals(RunResult("refused", "模型拒绝了本次请求"), result)
    }

    @Test fun rejectsNonFinalMalformedAndIncompleteInputsWithoutEchoingArbitraryFields() = runBlocking {
        val part = refusal(JsonPrimitive(note))
        val inputs = listOf(
            message(part, phase = "commentary"), message(part, phase = "unknown"),
            JsonObject(message(part) + ("role" to JsonPrimitive("user"))),
            JsonObject(message(part) + ("status" to JsonPrimitive("in_progress"))),
            message(refusal(JsonObject(mapOf("text" to JsonPrimitive(note))))),
            message(JsonObject(mapOf("type" to JsonPrimitive("refusal"), "text" to JsonPrimitive(note)))),
            message(part, buildJsonObject { put("type", "unsupported"); put("text", note) }),
        )
        for (input in inputs) {
            val result = AahEngine { JsonArray(listOf(aahTestCall("file"), input)) }.run(aahTestTurn())
            assertEquals("failed", result.status)
            assertFalse(note in result.message)
        }
    }

    @Test fun redactsAcrossRefusalPartsAndTheDisplayBoundaryBeforeSavingTheFailure() = runBlocking {
        val key = "custom!credential.that.crosses.the.limit"
        val prefix = "a".repeat(279) + "📄" + "b".repeat(100)
        val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/project", "https://example.test/responses", "fixture")
        val run = StudioRun(RunKind.MODEL, "Files", ApprovalMode.AUTO, phase = RunPhase.ACTIVE)
        val file = files.root.resolve("task.json")
        val task = StudioTaskExecution(StudioTaskStore(file), StudioTaskRecord(scope, "Read a file", run = run))
        task.start()
        var requests = 0
        val result = AahEngine.withTransport(redactionKey = key) {
            requests++
            AahResponse(JsonArray(listOf(message(refusal(JsonPrimitive(prefix + key.take(6)))),
                message(refusal(JsonPrimitive(key.drop(6) + "!"))))))
        }.run(aahTestTurn(mode = TaskMode.PROJECT, repair = { error("Unexpected repair") },
            log = { line -> task.checkpoint { it.note(line) } }))
        val expected = prefix + "[credential]!"
        assertEquals(RunResult("refused", expected), result)
        assertEquals(1, requests)
        val failure = assertThrows(IllegalStateException::class.java) {
            run.requireCompletedModelResult(result, true, RelayFailure.upstream(503), "failed")
        }
        val reason = requireNotNull(failure.message)
        task.checkpoint { it.copy(reason = reason).note(reason) }
        task.finish(StudioTaskStatus.FAILED, reason)
        val restored = requireNotNull(StudioTaskStore(file).load())
        assertEquals(StudioTaskStatus.FAILED, restored.status)
        assertEquals(expected, restored.run?.reason)
        assertEquals("AAH 回合已开始\n$expected\n", restored.run?.log)
        assertEquals("a".repeat(279), restored.endNote)
        assertFalse(file.readText().contains(key.take(6)))
    }

    @Test fun redactsBeforeApplyingTheLongerFinalAnswerLimitToo() = runBlocking {
        val key = "custom!credential.that.crosses.the.limit"
        val prefix = "x".repeat(16 * 1024 - 20)
        val result = AahEngine.withTransport(redactionKey = key) {
            AahResponse(JsonArray(listOf(aahTestMessage(prefix + key))))
        }.run(aahTestTurn())
        assertEquals(RunResult("completed", prefix + "[credential]"), result)
    }

    @Test fun appliesTheExistingUnicodeSafeUserFacingDisplayLimitToRefusals() = runBlocking {
        val text = "📄".repeat(12_000)
        val result = AahEngine { JsonArray(listOf(message(refusal(JsonPrimitive(text))))) }.run(aahTestTurn())
        val marker = "\n[答复已截断]"
        assertEquals("refused", result.status)
        assertTrue(result.message.endsWith(marker))
        val shown = result.message.removeSuffix(marker)
        assertTrue(shown.isNotEmpty() && text.startsWith(shown) && !shown.last().isHighSurrogate())
        assertTrue(result.message.length <= STUDIO_FAILURE_LIMIT)
    }
}
