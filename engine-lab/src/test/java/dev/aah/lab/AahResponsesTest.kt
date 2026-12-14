package dev.aah.lab

import java.io.IOException
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AahResponsesTest {
    @Test fun projectRulesPrecedeHistoryAndOnlyCurrentReceiptsCanVerifyThisTurn() {
        val build = aahTestCall("old", name = "build_apk")
        val output = Json.parseToJsonElement(
            """{"type":"function_call_output","call_id":"old","output":"private success"}""").jsonObject
        val image = "data:image/jpeg;base64,AQID"
        val responses = AahResponses(aahTestTurn(mode = TaskMode.NEW_PROJECT, restored = listOf(build, output),
            image = image, toolNames = setOf("build_apk"), remainingRequests = { 12 }))
        val request = responses.request()
        assertFalse("instructions" in request)
        assertEquals(JsonPrimitive(true), request["parallel_tool_calls"])
        val input = request.getValue("input").jsonArray
        assertEquals(5, input.size)
        val rules = input.first().jsonObject
        assertEquals(JsonPrimitive("developer"), rules["role"])
        assertEquals(JsonPrimitive("rules"), rules.getValue("content").jsonArray.single().jsonObject["text"])
        assertEquals(listOf(build, output), input.subList(1, 3))
        assertEquals(JsonPrimitive("user"), input[3].jsonObject["role"])
        assertTrue(image in input[3].toString())
        assertEquals(JsonPrimitive("developer"), input.last().jsonObject["role"])
        assertTrue("No APK build result this turn" in request.aahProgress())
        assertFalse("private" in request.aahProgress())
        assertTrue(responses.accept(JsonArray(listOf(build))).calls.isEmpty())
        assertEquals(request, responses.request())
    }

    @Test fun omitsProjectProgressWithoutToolsOrOutsideAndroidProjects() {
        val turns = listOf(
            aahTestTurn(mode = TaskMode.PROJECT, toolNames = emptySet(), remainingRequests = { error("unused") }),
            aahTestTurn(mode = TaskMode.CODE, remainingRequests = { error("unused") }),
        )
        for (turn in turns) {
            val request = AahResponses(turn).request()
            assertEquals(JsonPrimitive(turn.instructions), request["instructions"])
            assertFalse("parallel_tool_calls" in request)
            assertEquals(JsonPrimitive("user"), request.getValue("input").jsonArray.single().jsonObject["role"])
        }
        val restricted = AahResponses(aahTestTurn(mode = TaskMode.PROJECT, toolNames = setOf("read_file")))
        assertFalse("APK" in restricted.request().aahProgress())
    }

    @Test fun aPartialWriteOrDelegatedWorkInvalidatesPreviousBuildEvidence() {
        val names = studioOrchestrationTools + setOf("build_apk", "apply_project_patch", "run_project_script")
        val responses = AahResponses(aahTestTurn(mode = TaskMode.PROJECT, toolNames = names))
        var count = 0
        fun call(name: String, success: Boolean = true): String {
            val output = aahTestCall("id${count++}", name = name)
            val call = responses.accept(JsonArray(listOf(output))).calls.single()
            responses.record(call, buildJsonObject {
                put("success", success)
                put("contentItems", buildJsonArray { add(buildJsonObject { put("text", "private") }) })
            })
            return responses.request().aahProgress()
        }
        assertTrue("build succeeded" in call("build_apk"))
        assertTrue("build succeeded" in call("run_project_script"))
        val failed = call("apply_project_patch", false)
        assertTrue("partial changes" in failed && "predates" in failed)
        for (tool in studioOrchestrationTools) {
            assertTrue("build succeeded" in call("build_apk"))
            val progress = call(tool)
            assertTrue("may have changed" in progress)
            assertFalse("build succeeded" in progress)
        }
    }

    @Test fun buildsStatelessResponsesRequestWithHistoryImageAndFunctionSchemas() {
        val history = listOf(aahTestMessage("prior"))
        val image = "data:image/jpeg;base64,AQID"
        val turn = aahTestTurn(restored = history, image = image)
        val responses = AahResponses(turn)
        val request = responses.request()
        assertEquals(JsonPrimitive(turn.model), request["model"])
        assertEquals(JsonPrimitive(turn.instructions), request["instructions"])
        assertEquals(JsonPrimitive(false), request["store"])
        assertEquals(JsonPrimitive(true), request["stream"])
        assertTrue(JsonPrimitive("reasoning.encrypted_content") in request.getValue("include").jsonArray)
        assertFalse("previous_response_id" in request)
        val tools = request.getValue("tools").jsonArray
        for ((index, spec) in turn.tools.withIndex()) {
            val function = tools[index].jsonObject
            assertEquals(JsonPrimitive("function"), function["type"])
            assertEquals(spec["name"], function["name"])
            assertEquals(spec["description"], function["description"])
            assertEquals(spec["inputSchema"], function["parameters"])
            assertFalse("inputSchema" in function)
        }
        val input = request.getValue("input").jsonArray
        assertEquals(history.single(), input.first())
        val user = input.last().jsonObject
        assertEquals(JsonPrimitive("user"), user["role"])
        val content = user.getValue("content").jsonArray
        assertEquals(JsonPrimitive("input_text"), content[0].jsonObject["type"])
        assertEquals(JsonPrimitive(turn.prompt), content[0].jsonObject["text"])
        assertEquals(JsonPrimitive("input_image"), content[1].jsonObject["type"])
        assertEquals(JsonPrimitive(image), content[1].jsonObject["image_url"])
        responses.addUserInput("continue")
        val next = responses.request().getValue("input").jsonArray
        assertEquals(input, next.dropLast(1))
        assertFalse("image_url" in next.last().toString())
    }

    @Test fun keepsOnlyAssistantOutputTextAsTheFinalAnswer() {
        val message = Json.parseToJsonElement("""{"type":"message","role":"assistant","phase":"final_answer",
            "content":[{"type":"output_text","text":"part "},{"type":"output_text","text":"two"}]}""")
        val reasoning = Json.parseToJsonElement("""{"type":"reasoning","summary":[{"type":"summary_text","text":"private"}]}""")
        val commentary = JsonObject(aahTestMessage("working") + ("phase" to JsonPrimitive("commentary")))
        val unknownPhase = JsonObject(aahTestMessage("working") + ("phase" to JsonPrimitive("unknown")))
        val responses = AahResponses(aahTestTurn())
        assertEquals("part two", responses.accept(JsonArray(listOf(reasoning, commentary, message))).answer)
        for (invalid in listOf(JsonArray(emptyList()), JsonArray(listOf(reasoning)), JsonArray(listOf(commentary)),
            JsonArray(listOf(unknownPhase)), JsonArray(listOf(aahTestMessage("  "))), JsonArray(listOf(JsonNull)))) {
            assertThrows(IOException::class.java) { responses.accept(invalid) }
        }
    }

    @Test fun replaysOnlyInputFieldsIncludingReasoningPhaseAndCompletedStatus() {
        val output = Json.parseToJsonElement("""[
            {"type":"reasoning","id":"rs_1","status":"completed","encrypted_content":"cipher",
             "summary":[{"type":"summary_text","text":"short","extra":"discard"}],
             "content":[{"type":"reasoning_text","text":"thinking","extra":"discard"}],"created_by":"discard"},
            {"type":"message","id":"msg_1","role":"assistant","phase":"partial_answer","status":"completed",
             "content":[{"type":"output_text","text":"part","annotations":[],"parsed":"discard"}],"extra":"discard"}
        ]""").jsonArray
        val call = JsonObject(aahTestCall("one") + mapOf("id" to JsonPrimitive("fc_1"),
            "status" to JsonPrimitive("completed"), "parsed_arguments" to JsonPrimitive("discard")))
        val responses = AahResponses(aahTestTurn())
        val batch = responses.accept(JsonArray(output + call))
        assertNull(batch.answer)
        val input = responses.request().getValue("input").jsonArray
        assertFalse("discard" in input.toString())
        val reasoning = input[1].jsonObject
        assertEquals(JsonPrimitive("cipher"), reasoning["encrypted_content"])
        assertEquals(JsonPrimitive("thinking"), reasoning.getValue("content").jsonArray.single().jsonObject["text"])
        assertEquals(JsonPrimitive("short"), reasoning.getValue("summary").jsonArray.single().jsonObject["text"])
        assertEquals(JsonPrimitive("partial_answer"), input[2].jsonObject["phase"])
        assertTrue(input.drop(1).all { it.jsonObject["status"] == JsonPrimitive("completed") })
        assertEquals(JsonObject(call - "parsed_arguments"), input[3])
        assertThrows(IOException::class.java) { responses.accept(output) }
    }

    @Test fun refusesMalformedOutputWithoutCommittingOrEchoingItsData() {
        val responses = AahResponses(aahTestTurn())
        val before = responses.request()
        val call = aahTestCall("two")
        val malformed = listOf(
            "call_id" to JsonPrimitive(""),
            "name" to JsonPrimitive("private"),
            "namespace" to JsonPrimitive("private"),
            "type" to JsonPrimitive("private"),
            "arguments" to JsonPrimitive("[]"),
            "arguments" to JsonObject(emptyMap()),
            "arguments" to JsonPrimitive("{\"private\":"),
        )
        for (field in malformed) {
            val output = JsonArray(listOf(aahTestCall("one"), JsonObject(call + field)))
            val error = assertThrows(IOException::class.java) { responses.accept(output) }
            assertFalse("private" in error.message.orEmpty())
            assertEquals(before, responses.request())
        }
    }

    @Test fun reusesRestoredReceiptAndRejectsAChangedCall() {
        val call = aahTestCall("checkpoint")
        val receipt = Json.parseToJsonElement(
            """{"type":"function_call_output","call_id":"checkpoint","output":"saved"}""").jsonObject
        val responses = AahResponses(aahTestTurn(restored = listOf(call, receipt)))
        val before = responses.request()
        val replay = responses.accept(JsonArray(listOf(call)))
        assertTrue(replay.calls.isEmpty())
        assertNull(replay.answer)
        assertEquals(before, responses.request())
        assertThrows(IOException::class.java) { responses.accept(JsonArray(listOf(aahTestCall("checkpoint", "other")))) }
    }
}
