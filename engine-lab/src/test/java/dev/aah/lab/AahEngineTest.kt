package dev.aah.lab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal fun aahTestTurn(
    mode: TaskMode = TaskMode.CODE,
    restored: List<JsonObject> = emptyList(),
    image: String? = null,
    transport: (() -> Boolean)? = null,
    output: (() -> Boolean)? = null,
    repair: (() -> String?)? = null,
    log: (String) -> Unit = {},
    toolNames: Set<String> = setOf("read_file", "write_file"),
    remainingRequests: (() -> Int)? = null,
    model: String = "fixture",
    dispatch: suspend (String, JsonObject) -> JsonObject = { _, _ -> error("Unexpected tool call") },
) = AgentTurn(
    model = model, mode = mode, instructions = "rules", prompt = "task",
    tools = toolNames.map {
        val fields = if (it == "build_apk") emptyMap() else mapOf("path" to extensionType("string"))
        extensionTool(it, "description", fields) { error("unused") }.spec()
    },
    restoredItems = restored, imageInput = image,
    accepts = { name, args ->
        name in toolNames && (if (name == "build_apk") args.isEmpty() else args["path"]?.jsonPrimitive?.isString == true)
    },
    dispatch = dispatch, allowTransportContinuation = transport, prepareOutputContinuation = output,
    continueRepair = repair, log = log, remainingRequests = remainingRequests,
)

internal fun aahTestCall(id: String, path: String = "src", name: String = "write_file") = buildJsonObject {
    put("type", "function_call")
    put("call_id", id)
    put("name", name)
    put("arguments", buildJsonObject { if (name != "build_apk") put("path", path) }.toString())
}

internal fun JsonObject.aahProgress() = getValue("input").jsonArray.last().jsonObject
    .getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content

internal fun aahTestMessage(text: String) = buildJsonObject {
    put("type", "message")
    put("role", "assistant")
    put("content", buildJsonArray { add(buildJsonObject { put("type", "output_text"); put("text", text) }) })
}

class AahEngineTest {
    private val final = JsonArray(listOf(aahTestMessage("done")))
    private val write = aahTestCall("one")
    private val read = aahTestCall("two", name = "read_file")
    private fun receipt(text: String, success: Boolean = true) = buildJsonObject {
        put("success", success)
        put("contentItems", buildJsonArray { add(buildJsonObject { put("type", "inputText"); put("text", text) }) })
    }

    @Test fun projectProgressUsesOnlyDispatchedReceiptsAndRefreshesTheBudgetOnRetry() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        val calls = mutableListOf<String>()
        val turn = aahTestTurn(mode = TaskMode.PROJECT, toolNames = setOf("build_apk", "read_file", "write_file"),
            remainingRequests = { 7 - requests.size }) { name, _ ->
            calls.add(name)
            receipt("private output", success = calls.size != 1)
        }
        val outcome = AahEngine { payload ->
            requests.add(payload)
            when (requests.size) {
                1 -> JsonArray(listOf(aahTestCall("initial", name = "build_apk")))
                2 -> JsonArray(listOf(aahTestMessage("private text"), read, write))
                3 -> throw AahRequestFailure(502)
                4 -> JsonArray(listOf(aahTestCall("check", name = "build_apk")))
                5 -> JsonArray(listOf(aahTestCall("edit", path = "private path")))
                6 -> JsonArray(listOf(aahTestCall("recheck", name = "build_apk")))
                else -> final
            }
        }.run(turn)
        assertEquals(RunResult("completed", "done"), outcome)
        assertEquals(listOf("build_apk", "read_file", "write_file", "build_apk", "write_file", "build_apk"), calls)
        val snapshots = requests.map { it.aahProgress() }
        assertEquals(7, snapshots.size)
        for ((i, request) in requests.withIndex()) {
            val input = request.getValue("input").jsonArray
            assertEquals(2, input.count { it.jsonObject["role"] == JsonPrimitive("developer") })
            assertTrue("at most ${7 - i}." in snapshots[i])
            assertFalse("private" in snapshots[i])
            if (i > 0) {
                val prior = requests[i - 1].getValue("input").jsonArray.dropLast(1)
                assertEquals(prior, input.take(prior.size))
            }
        }
        assertTrue("build failed" in snapshots[1])
        assertTrue("latest write" in snapshots[2])
        assertTrue("build succeeded" in snapshots[4])
        assertTrue("predates" in snapshots[5])
        assertTrue("build succeeded" in snapshots[6] && "last request" in snapshots[6])
        val retry = requests[3].getValue("input").jsonArray.dropLast(1)
        assertEquals(requests[2].getValue("input").jsonArray.dropLast(1), retry)
        assertEquals(listOf("two", "one", "two", "one"), retry.takeLast(4).map {
            it.jsonObject.getValue("call_id").jsonPrimitive.content
        })
    }

    @Test fun runsInOrderAndPairsEachUniqueCallOnceAcrossResponses() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        val tools = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val reasoning = Json.parseToJsonElement("""{"type":"reasoning","encrypted_content":"private"}""")
        val engine = AahEngine { payload ->
            requests.add(payload)
            when (requests.size) {
                1 -> JsonArray(listOf(reasoning, aahTestMessage("working"), write, read, write))
                2 -> JsonArray(listOf(write))
                else -> final
            }
        }
        val result = engine.run(aahTestTurn(log = { logs.add(it) }) { name, _ ->
            tools.add(name)
            receipt("result of $name")
        })
        assertEquals(RunResult("completed", "done"), result)
        assertEquals(listOf("write_file", "read_file"), tools)
        assertEquals(3, requests.size)
        assertEquals(1, requests.first().getValue("input").jsonArray.size)
        val inputs = requests.last().getValue("input").jsonArray
        assertEquals(listOf(reasoning, aahTestMessage("working"), write, read), inputs.subList(1, 5))
        assertEquals(listOf("one", "two"), inputs.drop(5).map { it.jsonObject.getValue("call_id").jsonPrimitive.content })
        assertEquals(listOf("result of write_file", "result of read_file"),
            inputs.drop(5).map { it.jsonObject.getValue("output").jsonPrimitive.content })
        assertTrue(inputs.drop(5).all { it.jsonObject["type"] == JsonPrimitive("function_call_output") })
        assertFalse(logs.joinToString().contains("private"))
    }

    @Test fun validatesTheWholeBatchBeforeAnySideEffect() = runBlocking {
        for (bad in listOf(aahTestCall("bad", name = "disabled"), aahTestCall("one", path = "other"),
            JsonObject(read + ("arguments" to JsonPrimitive("{}"))),
            JsonObject(read + ("status" to JsonPrimitive("incomplete"))))) {
            val result = AahEngine { JsonArray(listOf(write, bad)) }.run(aahTestTurn())
            assertEquals("failed", result.status)
        }
        val excess = JsonArray((0..TaskMode.CODE.toolCalls).map { aahTestCall("id$it") })
        val limit = runCatching { AahEngine { excess }.run(aahTestTurn()) }.exceptionOrNull()
        assertTrue(limit is EngineTurnInterrupted)
    }

    @Test fun rejectsConflictingReplayBeforeRunningANewCall() = runBlocking {
        var writes = 0
        val engine = AahEngine {
            if (writes == 0) JsonArray(listOf(write)) else JsonArray(listOf(read, aahTestCall("one", "different")))
        }
        val result = engine.run(aahTestTurn { _, _ -> writes++; receipt("ok") })
        assertEquals("failed", result.status)
        assertEquals(1, writes)
    }

    @Test fun toolLimitStopsBeforeDispatchingAnyPartOfAnOversizedSecondBatch() {
        val mode = TaskMode.DOCUMENT
        var requests = 0
        var dispatched = 0
        val limit = assertThrows(EngineTurnInterrupted::class.java) {
            runBlocking {
                AahEngine {
                    if (++requests == 1) JsonArray(List(mode.toolCalls - 1) { aahTestCall("prior-$it") })
                    else JsonArray(listOf(write, read))
                }.run(aahTestTurn(mode = mode) { _, _ -> dispatched++; receipt("saved") })
            }
        }
        assertTrue("${mode.toolCalls} 次工具调用上限" in limit.message.orEmpty())
        assertEquals(2, requests)
        assertEquals(mode.toolCalls - 1, dispatched)
    }

    @Test fun toolLimitDoesNotOverrideARefusalOrInvalidCallLaterInTheBatch() = runBlocking {
        val calls = (0..TaskMode.DOCUMENT.toolCalls).map { aahTestCall("id$it") }
        val refusal = Json.parseToJsonElement("""{"type":"message","role":"assistant",
            "content":[{"type":"refusal","refusal":"denied"}]}""")
        val turn = aahTestTurn(mode = TaskMode.DOCUMENT)
        val refused = AahEngine { JsonArray(calls + refusal) }.run(turn)
        assertEquals(RunResult(AAH_REFUSED, "denied"), refused)
        val invalid = AahEngine { JsonArray(calls + aahTestCall("invalid", name = "disabled")) }.run(turn)
        assertEquals("failed", invalid.status)
    }

    @Test fun failedToolResultAndRepairPromptRemainInTheSameConversation() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        var checks = 0
        val result = AahEngine {
            requests.add(it)
            when (requests.size) {
                1 -> JsonArray(listOf(write))
                2 -> JsonArray(listOf(aahTestMessage("first answer")))
                else -> final
            }
        }.run(aahTestTurn(repair = { if (++checks == 1) "repair it" else null }) { _, _ -> receipt("diagnostic", false) })
        assertEquals(RunResult("completed", "done"), result)
        assertEquals(2, checks)
        val input = requests.last().getValue("input").jsonArray
        assertEquals(JsonPrimitive("Tool failed\ndiagnostic"), input[2].jsonObject["output"])
        assertEquals(aahTestMessage("first answer"), input[3])
        assertTrue("repair it" in input.last().toString())
    }

    @Test fun clipsLongDisplayAtACharacterBoundaryButKeepsRepairHistoryIntact() = runBlocking {
        val marker = "\n[答复已截断]"
        val prefix = "a".repeat(16 * 1024 - marker.length - 1)
        val answer = aahTestMessage(prefix + "🌏" + "complete ending")
        var checks = 0
        val outcome = AahEngine {
            if (checks != 0) assertEquals(answer, it.getValue("input").jsonArray[1])
            JsonArray(listOf(answer))
        }.run(aahTestTurn(repair = { if (++checks == 1) "continue" else null }))
        assertEquals(2, checks)
        assertEquals(prefix + marker, outcome.message)
    }

    @Test fun denialHoldAndCancellationStopTheBatchWithoutRetry() {
        for (reason in listOf(ToolApprovalDenied("denied"), TaskHold(RunPhase.PAUSED, "hold"), CancellationException())) {
            var executed = 0
            val thrown = assertThrows(Exception::class.java) {
                runBlocking {
                    AahEngine { JsonArray(listOf(write, read)) }.run(aahTestTurn(mode = TaskMode.PROJECT) { _, _ ->
                        executed++
                        throw reason
                    })
                }
            }
            assertSame(reason, thrown)
            assertEquals(1, executed)
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                AahEngine { currentCoroutineContext().cancel(); JsonArray(listOf(write)) }.run(aahTestTurn())
            }
        }
    }

    @Test fun retriesOnlyTheUncommittedRequestThenContinuesOnce() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        var edits = 0
        val outcome = AahEngine {
            requests.add(it)
            if (requests.size == 1) JsonArray(listOf(write)) else throw AahRequestFailure(502)
        }.run(aahTestTurn(mode = TaskMode.PROJECT, transport = { true }) { _, _ -> edits++; receipt("saved") })
        assertEquals("failed", outcome.status)
        assertEquals(1, edits)
        assertEquals(7, requests.size)
        assertEquals(1, requests.subList(1, 4).distinct().size)
        assertEquals(1, requests.subList(4, 7).distinct().size)
        assertTrue("Continue the original task" in requests.last().toString())
        assertTrue(requests.drop(1).all { "saved" in it.toString() })
    }

    @Test fun outputLimitCanContinueOnlyOnceWithPriorReceipts() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        var continuations = 0
        val outcome = AahEngine {
            requests.add(it)
            if (requests.size == 1) JsonArray(listOf(write)) else throw AahRequestFailure(422)
        }.run(aahTestTurn(output = { continuations++; true }) { _, _ -> receipt("saved") })
        assertEquals("failed", outcome.status)
        assertEquals(3, requests.size)
        assertEquals(1, continuations)
        assertTrue("saved" in requests.last().toString())
        assertTrue("exceeded its single-response output limit" in requests.last().toString())
    }

    @Test fun respectsRequestBudgetAndStopsAtPermanentOrDisallowedFailures() = runBlocking {
        var count = 0
        val outcome = AahEngine { count++; JsonArray(listOf(write)) }
            .run(aahTestTurn(mode = TaskMode.DOCUMENT) { _, _ -> receipt("ok") })
        assertEquals("failed", outcome.status)
        assertEquals(TaskMode.DOCUMENT.modelRequests, count)
        for (status in listOf(401, 403, 413, 422, 429, 500, 503)) {
            count = 0
            val failure = AahEngine { count++; throw AahRequestFailure(status) }.run(
                aahTestTurn(mode = TaskMode.PROJECT, transport = { false }, output = { false }))
            assertEquals("failed", failure.status)
            assertEquals(1, count)
        }
    }
}
