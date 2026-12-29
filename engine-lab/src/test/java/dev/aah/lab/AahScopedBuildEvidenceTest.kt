package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AahScopedBuildEvidenceTest {
    private fun runFixture(flash: Boolean, buildB: Boolean = true): List<String> = runBlocking {
        val tools = setOf("build_apk", "write_file")
        val protocol = StudioProjectToolProtocol(mapOf("b" to "Display B", "a" to "Display A"),
            mapOf("b" to if (buildB) tools else setOf("write_file"), "a" to tools),
            tools.sorted().map { name -> extensionTool(name, name) { error("fixture") }.spec() })
        val steps = listOf("a" to "build_apk", "b" to "write_file") +
            if (buildB) listOf("b" to "build_apk", "a" to "write_file") else emptyList()
        val snapshots = mutableListOf<String>()
        val turn = AgentTurn("fixture", TaskMode.PROJECT, protocol.instructions, "Check both projects.", protocol.specs,
            emptyList(), null, accepts = { n, a -> protocol.resolve(n, a) { _, _ -> true } != null },
            dispatch = { _, _ ->
                buildJsonObject { put("success", true); put("contentItems", buildJsonArray {
                    add(buildJsonObject { put("text", "untrusted receipt content") })
                }) }
            }, replayProjectCheckpoints = flash)
        val result = AahEngine { req ->
            snapshots += req.aahProgress()
            val step = steps.getOrNull(snapshots.lastIndex)
            if (step == null) JsonArray(listOf(aahTestMessage("checked"))) else JsonArray(listOf(buildJsonObject {
                put("type", "function_call"); put("name", step.second); put("call_id", "c${snapshots.size}")
                put("arguments", buildJsonObject { put("project_id", step.first) }.toString())
            }))
        }.run(turn)
        assertEquals(RunResult("completed", "checked"), result)
        assertTrue(snapshots.none { "Display A" in it || "Display B" in it || "untrusted receipt content" in it })
        return@runBlocking snapshots
    }

    @Test fun compactAndOrdinaryTailsDoNotTransferBuildReceiptsAcrossProjects() {
        for (flash in listOf(false, true)) {
            val snapshots = runFixture(flash)
            assertTrue(snapshots[2], "a: APK build succeeded" in snapshots[2])
            assertTrue(snapshots[2], "b: no APK build" in snapshots[2])
            assertTrue(snapshots[4], "a: APK build predates a write attempt" in snapshots[4])
            assertTrue(snapshots[4], "b: APK build succeeded" in snapshots[4])
        }
    }

    @Test fun writesInAProjectWithoutBuildCapabilityDoNotDirtyAnotherProjectsApk() {
        for (flash in listOf(false, true)) {
            val snapshot = runFixture(flash, buildB = false).last()
            assertTrue(snapshot, "a: APK build succeeded" in snapshot)
            assertFalse(snapshot, "b: APK" in snapshot || "b: no APK" in snapshot)
        }
    }
}
