package dev.aah.lab

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AahFlashCheckpointsTest {
    private val names = setOf("read_file", "write_file", "build_apk") + studioOrchestrationTools
    private fun turn(
        replay: Boolean = true,
        budget: () -> Int = { 12 },
        dispatch: suspend (String, JsonObject) -> JsonObject = { _, _ -> error("unexpected dispatch") },
    ): AgentTurn {
        val template = aahTestTurn(mode = TaskMode.PROJECT, toolNames = names)
        return AgentTurn(
            "deepseek-flash", template.mode, template.instructions, template.prompt, template.tools,
            emptyList(), null, template.accepts, dispatch,
            projectPreflight = "Device preflight: 可用 4567 MiB. ", replayProjectCheckpoints = replay,
            remainingRequests = budget,
        )
    }

    private fun receipt(text: String = "private data", success: Boolean = true) = buildJsonObject {
        put("success", success)
        put("contentItems", buildJsonArray { add(buildJsonObject { put("text", text) }) })
    }
    private fun JsonObject.items() = getValue("input").jsonArray

    @Test fun onlyKnownOfficialFlashUsesDeveloperCheckpoints() {
        fun enabled(model: String, base: String = "https://api.deepseek.com") =
            CodexProvider(ProviderSettings(base, model, "fixture"), names, TaskMode.PROJECT)
                .use { it.replayProjectCheckpoints }
        assertTrue(enabled("deepseek-flash"))
        assertTrue(enabled("deepseek-v4-flash", "https://api.deepseek.com/v1"))
        assertTrue(enabled("deepseek-v4-flash-vision-exp"))
        assertFalse(enabled("deepseek-v4-pro"))
        assertFalse(enabled("deepseek-flash-next"))
        assertFalse(enabled("deepseek-flash", "https://api.deepseek.com.invalid"))
        assertFalse(enabled("deepseek-flash", "https://api.deepseek.com:8443"))
    }

    @Test fun acceptedBatchesPreserveCompletePriorInputsAndToolPairsAcrossRetry() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        val dispatched = mutableListOf<String>()
        val engine = AahEngine { payload ->
            requests += payload
            when (requests.size) {
                1 -> JsonArray(listOf(aahTestCall("one", name = "build_apk")))
                2 -> throw AahRequestFailure(502)
                3 -> JsonArray(listOf(aahTestMessage("private commentary"),
                    aahTestCall("r", name = "read_file"), aahTestCall("w", name = "write_file")))
                4 -> JsonArray(listOf(aahTestCall("flow", name = studioOrchestrationTools.first())))
                else -> JsonArray(listOf(aahTestMessage("done")))
            }
        }
        val outcome = engine.run(turn(budget = { 5 - requests.size }) { name, _ ->
            dispatched += name
            receipt(success = name != "write_file")
        })
        assertEquals(RunResult("completed", "done"), outcome)
        assertEquals(listOf("build_apk", "read_file", "write_file", studioOrchestrationTools.first()), dispatched)
        assertEquals(5, requests.size)
        for (i in listOf(0, 2, 3)) {
            val prior = requests[i].items()
            assertEquals(prior, requests[i + 1].items().take(prior.size))
        }
        assertEquals(requests[1].items().dropLast(1), requests[2].items().dropLast(1))
        assertFalse("at most 4 requests" in requests.last().toString())
        assertTrue("APK build succeeded" in requests[2].aahProgress())
        assertTrue("predates" in requests[3].aahProgress() && "partial changes" in requests[3].aahProgress())
        assertTrue("delegated" in requests[4].aahProgress() && "last request" in requests[4].aahProgress())
        assertFalse("succeeded" in requests[4].aahProgress())
        val items = requests.last().items()
        val host = items.filter { it.jsonObject["role"] == JsonPrimitive("developer") }
        assertEquals(1, host.count { "4567 MiB" in it.toString() })
        assertTrue(host.none { "private" in it.toString() })
        val batch = items.indexOfFirst { it.jsonObject["call_id"] == JsonPrimitive("r") }
        assertEquals(listOf("r", "w", "r", "w"), items.drop(batch).take(4).map {
            it.jsonObject.getValue("call_id").jsonPrimitive.content
        })
    }

    @Test fun previewsInvalidBatchesAndDuplicateCallsLeaveNoGhostCheckpoints() {
        val responses = AahResponses(turn())
        val request = responses.request()
        val call = aahTestCall("same")
        assertEquals(request, responses.request())
        assertThrows(IOException::class.java) { responses.accept(JsonArray(listOf(call, JsonNull))) }
        assertEquals(request, responses.request())
        val accepted = responses.accept(JsonArray(listOf(call))).calls.single()
        responses.record(accepted, receipt())
        val next = responses.request()
        assertTrue(responses.accept(JsonArray(listOf(call))).calls.isEmpty())
        assertEquals(next, responses.request())
        assertEquals(request, AahResponses(turn()).request())
    }

    private fun fullRun(writeAtThird: Boolean, successfulWrite: Boolean = true, replay: Boolean = true): List<JsonObject> {
        var budget = 24
        val responses = AahResponses(turn(replay = replay, budget = { budget }))
        return (1..24).map { number ->
            val request = responses.measuredRequest()
            assertEquals(request.body.wireBytes(), request.wireBytes)
            assertTrue("at most $budget" in request.body.aahProgress())
            assertEquals(budget == 1, "This is the last request" in request.body.aahProgress())
            budget--
            if (number < 24) {
                val name = if (writeAtThird && number == 3) "write_file" else "read_file"
                val call = aahTestCall("call$number", name = name)
                val accepted = responses.accept(JsonArray(listOf(call))).calls.single()
                responses.record(accepted, receipt("回执$number", name != "write_file" || successfulWrite))
            }
            request.body
        }
    }

    @Test fun aFullCheckpointBudgetFreezesTheCommittedPrefixWithoutLosingCurrentFacts() {
        val requests = fullRun(writeAtThird = true)
        val previous = requests[20].items()
        val current = requests[21].items()
        val historical = previous.drop(1).dropLast(1).filter { it.jsonObject["role"] == JsonPrimitive("developer") }
        val bytes = historical.sumOf { it.jsonObject.wireBytes() + 1 }
        assertTrue(bytes <= 4 * 1024)
        assertTrue(bytes + previous.last().jsonObject.wireBytes() + 1 > 4 * 1024)
        // The old projection cleared the entire prefix on request 22. Its fallback sent
        // rules and task, then the first tool call with no checkpoint ahead of it.
        val fallback = fullRun(writeAtThird = true, replay = false)[21].items()
        fun sharedWithPrevious(input: JsonArray) = previous.zip(input).takeWhile { it.first == it.second }.size
        assertEquals(2, sharedWithPrevious(fallback))
        assertEquals(62, sharedWithPrevious(current))
        for ((index, request) in requests.withIndex().drop(21)) {
            val items = request.items()
            assertEquals(historical, items.drop(1).dropLast(1).filter { it.jsonObject["role"] == JsonPrimitive("developer") })
            assertTrue("$index receipts" in request.aahProgress())
            assertTrue("no build after latest write" in request.aahProgress())
            assertEquals((1..index).flatMap { listOf("call$it", "call$it") },
                items.mapNotNull { it.jsonObject["call_id"]?.jsonPrimitive?.content })
        }
    }

    @Test fun readOnlyAndFailedWriteRunsRetainTheLastBudgetAndActualOutcome() {
        val reads = fullRun(writeAtThird = false)
        for ((first, second) in reads.zipWithNext()) {
            assertEquals(first.items(), second.items().take(first.items().size))
        }
        val last = fullRun(writeAtThird = true, successfulWrite = false).last()
        assertTrue("write failed, partial changes possible" in last.aahProgress())
        assertFalse("no build after latest write" in last.aahProgress())
        assertTrue("Tool failed" in last.toString())
        assertTrue(last.items().filter { it.jsonObject["role"] == JsonPrimitive("developer") }
            .none { "回执" in it.toString() })
    }

    @Test fun anUnsentOverflowDoesNotFreezeButAnAcceptedOverflowStopsEvenSmallerInsertions() {
        val checkpoints = FlashCheckpoints()
        val rules = buildJsonObject { put("role", "developer") }
        val input = mutableListOf<JsonObject>()
        fun project(text: String) = requireNotNull(checkpoints.project(rules, input, baseBytes = 100) {
            buildJsonObject { put("text", text) }
        }).input
        fun accept(number: Int) {
            val item = aahTestMessage("reply $number")
            input += item
            checkpoints.commit(item)
        }
        project("x".repeat(4096)) // Unsent retry.
        val first = project("accepted").last()
        accept(1)
        assertEquals(first, project("x".repeat(4096))[1])
        accept(2)
        project("short")
        accept(3)
        val live = project("latest")
        assertEquals(listOf(rules, first) + input, live.dropLast(1))
        assertEquals(JsonPrimitive("latest"), live.last().jsonObject["text"])
    }

    @Test fun optionalCheckpointsYieldToRealReceiptsBeforeTheWireLimit() {
        fun run(replay: Boolean, result: String): JsonObject {
            val responses = AahResponses(turn(replay))
            responses.request()
            val call = responses.accept(JsonArray(listOf(aahTestCall("one")))).calls.single()
            responses.record(call, receipt(result))
            return responses.request()
        }
        val limit = 512 * 1024
        val overhead = run(false, "").toString().toByteArray().size
        val softLimit = 480 * 1024
        val exact = "x".repeat(softLimit - run(true, "").wireBytes())
        assertEquals(softLimit, run(true, exact).wireBytes())
        assertTrue("Host checkpoint" in run(true, exact).aahProgress())
        assertEquals(run(false, exact + "x"), run(true, exact + "x"))
        val payload = "x".repeat(limit - overhead)
        val legacy = run(false, payload)
        assertEquals(limit, legacy.toString().toByteArray().size)
        assertEquals(legacy, run(true, payload))
    }

    @Test fun upstream413NeverReplaysThePost() = runBlocking {
        var sent = 0
        val result = AahEngine { sent++; throw AahRequestFailure(413) }.run(turn())
        assertEquals("failed", result.status)
        assertEquals(1, sent)
    }
}
