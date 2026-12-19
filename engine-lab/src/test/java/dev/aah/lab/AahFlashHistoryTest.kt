package dev.aah.lab

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AahFlashHistoryTest {
    private fun state(budget: () -> Int): AahResponses {
        val template = aahTestTurn(mode = TaskMode.PROJECT, toolNames = setOf("read_file", STUDIO_ASK_USER_QUESTION))
        return AahResponses(AgentTurn(
            "deepseek-flash", template.mode, template.instructions, template.prompt, template.tools,
            emptyList(), null, template.accepts, template.dispatch,
            replayProjectCheckpoints = true, remainingRequests = budget,
        ))
    }

    private fun receipt(text: String) = buildJsonObject {
        put("success", true)
        put("contentItems", buildJsonArray { add(buildJsonObject { put("text", text) }) })
    }

    @Test fun compactionPollsOnceAndPinsDecisionsAndCallPairsInsteadOfOlderCheckpoints() {
        var polls = 0
        val responses = state { polls++; 3 }
        assertTrue("Host checkpoint" in responses.request().aahProgress())
        val calls = listOf(aahTestCall("decision", name = STUDIO_ASK_USER_QUESTION)) +
            (1..18).map { aahTestCall("read$it", name = "read_file") }
        val answer = "决定🌏".repeat(300)
        for (call in responses.accept(JsonArray(calls)).calls) {
            responses.record(call, receipt(if (call.id == "decision") answer else "文".repeat(10_000)))
        }

        val measured = responses.measuredRequest()
        val compact = measured.body
        assertEquals(compact.wireBytes(), measured.wireBytes)
        assertEquals(2, polls)
        assertTrue(compact.wireBytes() <= MAX_MODEL_REQUEST_BYTES)
        assertTrue("history was shortened" in compact.aahProgress())
        assertFalse("Host checkpoint" in compact.toString())
        val pairs = compact.getValue("input").jsonArray.drop(2).dropLast(1)
        assertEquals(calls, pairs.take(calls.size))
        val outputs = pairs.drop(calls.size)
        assertEquals(JsonPrimitive(answer), outputs.first().jsonObject["output"])
        assertEquals(calls.map { it["call_id"] }, outputs.map { it.jsonObject["call_id"] })
        assertEquals(compact, responses.request())
        assertEquals(3, polls)
    }

    @Test fun repackingAnUnsentAttemptDropsPendingEvenWhenAllReceiptsStillFit() {
        val responses = state { 3 }
        assertTrue("Host checkpoint" in responses.request().aahProgress())
        val smaller = responses.request(MAX_MODEL_REQUEST_BYTES - 100)
        assertFalse("Host checkpoint" in smaller.toString())
        assertFalse("history was shortened" in smaller.aahProgress())
        val call = responses.accept(JsonArray(listOf(aahTestCall("read", name = "read_file")))).calls.single()
        responses.record(call, receipt("current"))
        val next = responses.request()
        assertTrue("current" in next.toString())
        assertFalse("Host checkpoint" in next.toString())
        assertEquals(2, next.getValue("input").jsonArray.count { it.jsonObject["role"] == JsonPrimitive("developer") })
    }
}
