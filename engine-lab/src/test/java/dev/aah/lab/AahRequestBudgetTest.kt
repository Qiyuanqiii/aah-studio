package dev.aah.lab

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AahRequestBudgetTest {
    private fun JsonObject.bytes() = toString().toByteArray(Charsets.UTF_8).size
    private fun JsonObject.input() = getValue("input").jsonArray.map { it.jsonObject }

    private fun receipt(text: String, success: Boolean = true) = buildJsonObject {
        put("success", success)
        put("contentItems", buildJsonArray { add(buildJsonObject { put("text", text) }) })
    }

    @Test fun measuresTheSerializedEnvelopeIncludingEscapesAndMultibyteText() {
        for (mode in listOf(TaskMode.PROJECT, TaskMode.CODE)) {
            val prefix = "旧答复🌏\n\"\\\t".repeat(10_000)
            fun request(padding: Int) = AahResponses(aahTestTurn(mode = mode,
                restored = listOf(aahTestMessage(prefix + "x".repeat(padding))))).request()
            val room = MAX_MODEL_REQUEST_BYTES - request(0).bytes()
            val exact = request(room)
            assertEquals(512 * 1024, exact.bytes())
            assertTrue("旧答复" in exact.toString())
            val reduced = request(room + 1)
            assertTrue(reduced.bytes() < MAX_MODEL_REQUEST_BYTES)
            assertFalse("旧答复" in reduced.toString())
            assertTrue("task" in reduced.toString())
            assertEquals(exact["tools"], reduced["tools"])
        }
    }

    @Test fun keepsTheRestartedTaskImageAndRepairEvenWhenDroppingRestoredCheckpoints() {
        val original = AahResponses(aahTestTurn()).request().input().single()
        val old = aahTestCall("checkpoint", "index.html", "read_file")
        val output = buildJsonObject {
            put("type", "function_call_output")
            put("call_id", "checkpoint")
            put("output", "私".repeat(180_000))
        }
        val image = "data:image/jpeg;base64,AQID"
        var polls = 0
        val history = AahResponses(aahTestTurn(mode = TaskMode.PROJECT,
            restored = listOf(aahTestMessage("older"), original, old, output), image = image,
            remainingRequests = { polls++; 3 }))
        val recent = history.accept(JsonArray(listOf(aahTestCall("current")))).calls.single()
        history.record(recent, receipt("saved"))
        history.addUserInput("repair from the last verified step")
        val request = history.request()
        assertEquals(1, polls)
        assertTrue(request.bytes() <= MAX_MODEL_REQUEST_BYTES)
        val users = request.input().filter { it["role"] == JsonPrimitive("user") }
        assertEquals(3, users.size)
        assertEquals(original, users[0])
        assertTrue(image in users[1].toString())
        assertTrue("repair" in users[2].toString())
        assertFalse("checkpoint" in request.toString())
        assertTrue("saved" in request.toString())
        assertFalse("read_file:returned" in request.aahProgress())
        assertTrue(history.accept(JsonArray(listOf(old))).calls.isEmpty())
        assertEquals(request, history.request())
        assertThrows(IOException::class.java) {
            history.accept(JsonArray(listOf(aahTestCall("checkpoint", "other", "read_file"))))
        }
    }

    @Test fun repacksOnlyUnsentProviderOverheadWithinOneRequestSlot() = runBlocking {
        val old = aahTestMessage("older".repeat(50_000))
        val turn = aahTestTurn(mode = TaskMode.PROJECT, restored = listOf(old))
        val measured = AahResponses(turn).request().bytes()
        var prepared = 0
        var sent = 0
        val errors = mutableListOf<String>()
        val result = AahEngine(errors::add) { request ->
            prepared++
            if (request.bytes() + 57 > measured) {
                throw AahRequestFailure(413, "local preflight", localInputLimit = measured - 57)
            }
            sent++
            assertFalse(old in request.input())
            JsonArray(listOf(aahTestMessage("done")))
        }.run(turn)
        assertEquals(RunResult("completed", "done"), result)
        assertEquals(2, prepared)
        assertEquals(1, sent)
        assertTrue(errors.isEmpty())

        var rejected = 0
        val failure = AahEngine(errors::add) { rejected++; throw AahRequestFailure(413) }.run(turn)
        assertEquals("failed", failure.status)
        assertEquals(1, rejected)
        assertTrue(errors.isEmpty())

        var oversized = 0
        val terminal = AahEngine(errors::add) {
            oversized++
            throw AahRequestFailure(413, "preflight $oversized", localInputLimit = measured - 57)
        }.run(turn)
        assertEquals(2, oversized)
        assertEquals(RunResult("failed", "preflight 2"), terminal)
        assertEquals(listOf("preflight 2"), errors)
    }

    @Test fun excerptsOversizedParallelResultsWithoutChangingCallsReasoningOrFailureStatus() {
        val history = AahResponses(aahTestTurn(mode = TaskMode.PROJECT))
        val reasoning = buildJsonObject { put("type", "reasoning"); put("encrypted_content", "cipher") }
        val calls = listOf(aahTestCall("a", name = "read_file"), aahTestCall("b", name = "read_file"))
        val batch = history.accept(JsonArray(listOf(reasoning) + calls))
        val text = "x".repeat(762) + "🌏".repeat(70_000) + "next:行号"
        for (call in batch.calls) history.record(call, receipt(text, success = call.id == "a"))
        val measured = history.measuredRequest()
        val request = measured.body
        assertEquals(request.bytes(), measured.wireBytes)
        assertTrue(request.bytes() <= MAX_MODEL_REQUEST_BYTES)
        val items = request.input().drop(2).dropLast(1)
        assertEquals(listOf(reasoning) + calls, items.take(3))
        assertEquals(listOf("a", "b"), items.takeLast(2).map { it.getValue("call_id").jsonPrimitive.content })
        val outputs = items.takeLast(2).map { it.getValue("output").jsonPrimitive.content }
        assertTrue(outputs.last().startsWith("Tool failed\n"))
        for (output in outputs) {
            assertTrue(" […] " in output && output.endsWith("next:行号"))
            assertEquals(output, output.toByteArray().decodeToString())
        }
        assertEquals(request, history.request())
    }

    @Test fun keepsDecisionsIntactEvenInAnOversizedBatchOfParallelReads() {
        for (name in listOf(STUDIO_ASK_USER_QUESTION, STUDIO_REQUEST_PLAN_REVIEW)) {
            val history = AahResponses(aahTestTurn(mode = TaskMode.PROJECT, toolNames = setOf(name, "read_file")))
            val calls = listOf(aahTestCall("decision", name = name)) +
                (1..18).map { aahTestCall("read$it", name = "read_file") }
            val answer = "决定🌏".repeat(300)
            for (call in history.accept(JsonArray(calls)).calls) {
                history.record(call, receipt(if (call.name == name) answer else "文".repeat(12_000)))
            }
            val request = history.request()
            assertTrue(request.bytes() <= MAX_MODEL_REQUEST_BYTES)
            val items = request.input().drop(2).dropLast(1)
            assertEquals(calls, items.take(calls.size))
            val outputs = items.drop(calls.size)
            assertEquals(calls.map { it["call_id"] }, outputs.map { it["call_id"] })
            assertEquals(JsonPrimitive(answer), outputs.first()["output"])
            assertTrue(outputs.drop(1).all { " […] " in it.toString() })
            assertFalse("决定" in request.aahProgress())
        }
    }

    @Test fun keepsUserDecisionsAndLatestEvidenceButNeverDispatchesAConflictingReplay() = runBlocking {
        val dispatches = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val decision = aahTestCall("choice", name = STUDIO_ASK_USER_QUESTION)
        val write = aahTestCall("write", "index.html")
        val read = aahTestCall("read", "index.html", "read_file")
        val reasoning = buildJsonObject {
            put("type", "reasoning")
            put("encrypted_content", "private-cipher".repeat(50_000))
        }
        val turn = aahTestTurn(mode = TaskMode.PROJECT, log = { logs.add(it) },
            toolNames = setOf(STUDIO_ASK_USER_QUESTION, "write_file", "read_file")) { name, _ ->
            dispatches += name
            receipt("private-$name-result", success = name != "read_file")
        }
        var calls = 0
        val result = AahEngine { request ->
            assertTrue(request.bytes() <= MAX_MODEL_REQUEST_BYTES)
            when (++calls) {
                1 -> JsonArray(listOf(decision))
                2 -> JsonArray(listOf(reasoning, write))
                3 -> {
                    assertFalse("private-cipher" in request.toString())
                    assertTrue("write_file:returned" in request.aahProgress())
                    JsonArray(listOf(write, read))
                }
                else -> {
                    val items = request.input()
                    assertEquals(listOf("choice", "choice", "read", "read"),
                        items.mapNotNull { it["call_id"]?.jsonPrimitive?.content })
                    assertTrue("private-ask_user_question-result" in items.toString())
                    assertTrue("private-read_file-result" in items.toString())
                    assertFalse("private" in request.aahProgress())
                    JsonArray(listOf(aahTestCall("new"), aahTestCall("write", "changed")))
                }
            }
        }.run(turn)
        assertEquals("failed", result.status)
        assertTrue("ID" in result.message)
        assertEquals(4, calls)
        assertEquals(listOf(STUDIO_ASK_USER_QUESTION, "write_file", "read_file"), dispatches)
        assertFalse("private" in logs.joinToString())
    }

    @Test fun irreducibleInputStopsBeforeAnyProviderCallOrRetry() = runBlocking {
        val image = "data:image/jpeg;base64," + "A".repeat(MAX_MODEL_REQUEST_BYTES)
        val errors = mutableListOf<String>()
        val result = AahEngine(errors::add) { error("must not reserve or send") }.run(
            aahTestTurn(mode = TaskMode.PROJECT, image = image, transport = { error("not transport") },
                output = { error("not an output limit") }))
        assertEquals("failed", result.status)
        assertEquals(listOf(result.message), errors)
        assertTrue("本地" in result.message && "512 KiB" in result.message && "未发送" in result.message)
        assertFalse("image/jpeg" in result.message)
    }
}
