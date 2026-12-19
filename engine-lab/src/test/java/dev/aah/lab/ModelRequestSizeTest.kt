package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ModelRequestSizeTest {
    private val escaped = "工程🌏\n\"\\\t\u0000"

    @Test fun oldItemsAreMeasuredOnceEvenAcrossRetriesAndBudgetChanges() {
        var traversals = 0
        val original = aahTestMessage(escaped.repeat(1000))
        val observed = JsonObject(object : Map<String, JsonElement> by original {
            override val entries: Set<Map.Entry<String, JsonElement>>
                get() {
                    traversals++
                    return original.entries
                }
        })
        var budget = 12
        val responses = AahResponses(aahTestTurn(mode = TaskMode.PROJECT, restored = listOf(observed),
            remainingRequests = { budget }))
        val initial = traversals
        assertTrue(initial > 0)
        val first = responses.measuredRequest()
        val retry = responses.measuredRequest()
        budget = 1
        responses.addUserInput(escaped)
        val last = responses.measuredRequest()
        assertEquals(initial, traversals)
        assertEquals(first.wireBytes, retry.wireBytes)
        assertNotEquals(first.wireBytes, last.wireBytes)
        for (measured in listOf(first, retry, last)) {
            assertEquals(measured.body.toString().toByteArray().size, measured.wireBytes)
        }
        assertTrue(traversals > initial)
    }

    @Test fun transportReceivesTheExactCountOfEachUnsentRepack() = runBlocking {
        for (mode in listOf(TaskMode.CODE, TaskMode.PROJECT, TaskMode.NEW_PROJECT)) {
            val old = aahTestMessage(escaped.repeat(6000))
            val turn = aahTestTurn(mode = mode, restored = listOf(old), image = "data:image/jpeg;base64,AA//BB==")
            val attempts = mutableListOf<ModelRequest>()
            val engine = AahEngine.withTransport { measured ->
                assertEquals(measured.body.toString().toByteArray().size, measured.wireBytes)
                attempts += measured
                if (attempts.size == 1) {
                    assertTrue(old in measured.body.getValue("input").jsonArray)
                    throw AahRequestFailure(413, localInputLimit = measured.wireBytes - 1)
                }
                assertFalse(old in measured.body.getValue("input").jsonArray)
                assertTrue("history was shortened" in measured.body.toString())
                assertTrue("AA//BB==" in measured.body.toString())
                AahResponse(JsonArray(listOf(aahTestMessage("done"))))
            }
            assertEquals(RunResult("completed", "done"), engine.run(turn))
            assertEquals(2, attempts.size)
            assertTrue(attempts[1].wireBytes < attempts[0].wireBytes)
        }
    }

    @Test fun exactLimitIsAcceptedAndOneMoreMandatoryByteIsRejected() {
        for (mode in listOf(TaskMode.CODE, TaskMode.PROJECT)) {
            fun request(padding: Int) = AahResponses(aahTestTurn(mode = mode, image = escaped + "x".repeat(padding)))
                .measuredRequest()
            val room = MAX_MODEL_REQUEST_BYTES - request(0).wireBytes
            val exact = request(room)
            assertEquals(MAX_MODEL_REQUEST_BYTES, exact.wireBytes)
            assertEquals(exact.wireBytes, exact.body.wireBytes())
            val failure = assertThrows(AahRequestFailure::class.java) { request(room + 1) }
            assertTrue(failure.localInputTooLarge)
            assertEquals(413, failure.status)
        }
    }
}
