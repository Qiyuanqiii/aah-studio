package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AahRequestPrefixTest {
    private val scope = StudioTaskScope(TaskMode.PROJECT, "fixture", "fixture", "fixture")
    private val names = setOf("read_file", "build_apk")

    private fun turn(
        record: StudioTaskRecord,
        freeMiB: Int,
        remaining: () -> Int = { 12 },
        dispatch: suspend (String, JsonObject) -> JsonObject = { _, _ -> error("unexpected tool") },
    ): AgentTurn {
        val runtime = ProjectRuntimeContext(scope.mode, true, "Inspect before editing.", "可用 $freeMiB MiB")
        return AgentTurn(
            model = scope.model, mode = scope.mode,
            instructions = aahProjectInstructions(scope.mode, names) + "\n" + runtime.instructions,
            prompt = record.task, tools = aahTestTurn(toolNames = names).tools,
            restoredItems = record.modelHistory(), imageInput = null,
            accepts = { name, _ -> name in names }, dispatch = dispatch,
            projectPreflight = runtime.progressPrefix, remainingRequests = remaining,
        )
    }

    @Test fun aNewObservationDoesNotBreakTheRestoredConversationPrefix() {
        val first = StudioTaskRecord(scope, "Original request").complete("历史内容".repeat(512), scope)
        val second = first.forNext("Read src/Main.kt on 2026-12-14", scope, false)
        val third = second.complete("Done", scope).forNext("Read src/Other.kt on 2026-12-15", scope, false)
        val before = AahResponses(turn(second, 4512)).request()
        val after = AahResponses(turn(third, 4390)).request()
        val oldInput = before.getValue("input").jsonArray
        val input = after.getValue("input").jsonArray
        // This measures serialization order, not a provider cache hit.
        val prefix = before.toString().substringBeforeLast(oldInput.last().toString())
        assertTrue(after.toString().startsWith(prefix))
        assertEquals(oldInput.dropLast(1), input.take(oldInput.size - 1))
        assertTrue("Inspect before editing." in input.first().toString())
        assertTrue(third.task in input[input.lastIndex - 1].toString())
        assertFalse("4512 MiB" in after.toString())
        assertFalse("4390 MiB" in input.dropLast(1).toString())
        assertEquals(JsonPrimitive("developer"), input.last().jsonObject["role"])
        assertTrue(after.aahProgress().startsWith("Device preflight: 可用 4390 MiB. "))
    }

    @Test fun retriesKeepTheObservationAndReceiptsButRefreshTheLastRequestHint() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        var reads = 0
        val input = turn(StudioTaskRecord(scope, "Read src/Main.kt"), 4512, { 3 - requests.size }) { _, _ ->
            reads++
            buildJsonObject {
                put("success", true)
                put("contentItems", buildJsonArray { add(buildJsonObject { put("text", "private output") }) })
            }
        }
        val result = AahEngine { payload ->
            requests += payload
            when (requests.size) {
                1 -> JsonArray(listOf(aahTestCall("read", "src/Main.kt", "read_file")))
                2 -> throw AahRequestFailure(502)
                else -> JsonArray(listOf(aahTestMessage("done")))
            }
        }.run(input)
        assertEquals(RunResult("completed", "done"), result)
        assertEquals(1, reads)
        assertEquals(3, requests.size)
        requests.forEachIndexed { index, request ->
            val snapshot = request.aahProgress()
            assertTrue(snapshot.startsWith("Device preflight: 可用 4512 MiB. "))
            assertFalse("private output" in snapshot)
            assertTrue("at most ${3 - index}." in snapshot)
            assertEquals(index == 2, "This is the last request" in snapshot)
            assertFalse("4512 MiB" in request.getValue("input").jsonArray.dropLast(1).toString())
        }
        val retry = requests[2].getValue("input").jsonArray.dropLast(1)
        assertEquals(requests[1].getValue("input").jsonArray.dropLast(1), retry)
        assertTrue("private output" in retry.last().toString())
    }

    @Test fun codexAndToolFreeProjectsKeepTheirOriginalRuntimeInstructions() {
        val project = ProjectRuntimeContext(TaskMode.PROJECT, false, "Rules", "可用 4512 MiB")
        assertEquals("Device preflight: 可用 4512 MiB. Rules", project.instructions)
        assertNull(project.progressPrefix)
        val nonProject = ProjectRuntimeContext(TaskMode.CODE, false, "Rules", "可用 4512 MiB")
        assertEquals("Rules", nonProject.instructions)
        assertNull(nonProject.progressPrefix)
        val child = ProjectRuntimeContext(TaskMode.NEW_PROJECT, true, "Child rules", null)
        assertEquals("Child rules", child.instructions)
        assertNull(child.progressPrefix)
    }
}
