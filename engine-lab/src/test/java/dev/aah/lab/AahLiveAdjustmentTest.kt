package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AahLiveAdjustmentTest {
    private val update = "User update: run tests only. Do not build, install, or launch."
    private fun answer(text: String) = JsonArray(listOf(aahTestMessage(text)))

    @Test fun activeChangeContinuesInsteadOfFinishingWithTheOldResponse() {
        runBlocking {
            var adjustment: String? = null
            val inputs = mutableListOf<JsonArray>()
            val engine = AahEngine { request ->
                val input = request.getValue("input").jsonArray
                inputs += input
                if (inputs.size == 1) {
                    assertFalse(update in input.toString())
                    adjustment = update
                    answer("Old answer")
                } else {
                    assertEquals(1, input.count { update in it.toString() })
                    assertTrue(input.any { "Old answer" in it.toString() })
                    answer("New answer")
                }
            }
            val result = engine.run(turn { adjustment })
            assertEquals(RunResult("completed", "New answer"), result)
            assertEquals(2, inputs.size)
        }
    }

    @Test fun activeChangeFollowsTheCompleteToolCallAndReceiptAndIsNotReplayed() {
        runBlocking {
            var adjustment: String? = null
            var calls = 0
            var requests = 0
            val engine = AahEngine { request ->
                val input = request.getValue("input").jsonArray
                when (++requests) {
                    1 -> JsonArray(listOf(aahTestCall("old", name = "build_apk")))
                    2 -> {
                        val receipt = input.indexOfFirst { it.jsonObject["type"] == JsonPrimitive("function_call_output") }
                        assertTrue(receipt >= 1)
                        assertEquals(JsonPrimitive("old"), input[receipt - 1].jsonObject["call_id"])
                        assertEquals(JsonPrimitive("old"), input[receipt].jsonObject["call_id"])
                        assertTrue("Tool failed" in input[receipt].toString())
                        assertTrue(update in input[receipt + 1].toString())
                        assertEquals(JsonPrimitive("user"), input[receipt + 1].jsonObject["role"])
                        JsonArray(listOf(aahTestCall("allowed", name = "test_project")))
                    }
                    3 -> {
                        assertEquals(1, input.count { update in it.toString() })
                        answer("Tests done")
                    }
                    else -> error("Unexpected extra request")
                }
            }
            val result = engine.run(turn({
                if (++calls == 1) {
                    assertEquals("build_apk", it)
                    adjustment = update
                    receipt(false, "Blocked by updated scope")
                } else {
                    assertEquals("test_project", it)
                    receipt(true, "JUnit passed")
                }
            }) { adjustment })
            assertEquals(RunResult("completed", "Tests done"), result)
            assertEquals(2, calls)
            assertEquals(3, requests)
        }
    }

    @Test fun activeChangeDoesNotBypassTheRequestBudget() {
        runBlocking {
            var requests = 0
            var adjustment: String? = null
            val engine = AahEngine {
                if (++requests < TaskMode.PROJECT.modelRequests) {
                    JsonArray(listOf(aahTestCall("test_$requests", name = "test_project")))
                } else {
                    adjustment = update
                    answer("Stale final answer with no request budget remaining")
                }
            }
            val result = engine.run(turn({ receipt(true, "Fixtures") }) { adjustment })
            assertEquals("failed", result.status)
            assertEquals(TaskMode.PROJECT.modelRequests, requests)
        }
    }

    private fun turn(
        dispatch: suspend (String) -> JsonObject = { error("unexpected tool") },
        adjustment: () -> String?,
    ) = AgentTurn(
        model = "fixture", mode = TaskMode.PROJECT, instructions = "rules", prompt = "Original user task",
        tools = listOf(
            extensionTool("build_apk", "build", emptyMap()) { error("unused") }.spec(),
            extensionTool("test_project", "test", emptyMap()) { error("unused") }.spec(),
        ),
        restoredItems = emptyList(), imageInput = null, accepts = { _, _ -> true },
        dispatch = { name, _ -> dispatch(name) }, currentUserAdjustment = adjustment,
    )

    private fun receipt(success: Boolean, text: String) = buildJsonObject {
        put("success", success)
        put("contentItems", buildJsonArray { add(buildJsonObject { put("text", text) }) })
    }
}
