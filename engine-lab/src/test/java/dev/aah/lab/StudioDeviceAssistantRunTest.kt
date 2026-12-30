package dev.aah.lab

import java.nio.file.Files
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StudioDeviceAssistantRunTest {
    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/example", "https://example.invalid", "test")
    private val coding = StudioRun(RunKind.MODEL, "example", ApprovalMode.REQUEST)

    @Test fun newTasksDefaultOffAndOnlyHistoricalModelTasksInheritThePreviousCatalog() {
        assertFalse(coding.deviceAssistant)
        assertEquals(JsonPrimitive(false), coding.json()["deviceAssistant"])
        val legacy = StudioRun.read(JsonObject(coding.json() - "deviceAssistant"))
        assertTrue(legacy.deviceAssistant)
        assertEquals(JsonPrimitive(true), legacy.json()["deviceAssistant"])
        val oldTask = StudioTaskRecord(scope, "legacy")
        assertTrue(oldTask.runForRestore().deviceAssistant)
        assertFalse(oldTask.copy(run = coding).runForRestore().deviceAssistant)
        for (kind in listOf(RunKind.BUILD, RunKind.TEST)) {
            val local = coding.copy(kind = kind).json()
            assertFalse("deviceAssistant" in local)
            assertFalse(StudioRun.read(local).deviceAssistant)
            assertFalse(StudioRun.read(JsonObject(local + ("deviceAssistant" to JsonPrimitive(true)))).deviceAssistant)
        }
        for (malformed in listOf(JsonPrimitive("true"), JsonNull, JsonPrimitive(1), JsonObject(emptyMap()))) {
            assertFalse(StudioRun.read(JsonObject(coding.json() + ("deviceAssistant" to malformed))).deviceAssistant)
        }
    }

    @Test fun restartPauseAndRetryPinTheOriginalModeWhileAFreshTurnMaySwitch() {
        for (mode in listOf(false, true)) {
            val dir = Files.createTempDirectory("studio-device-mode").toFile()
            try {
                val file = dir.resolve("tasks.json")
                val initial = coding.copy(deviceAssistant = mode)
                StudioTaskStore(file).start(StudioTaskRecord(scope, "first", run = initial))
                val store = StudioTaskStore(file)
                val claimed = store.claim(store.load()!!)!!
                val interrupted = claimed.run!!.interrupted(readOnly = true)
                assertEquals(RunPhase.QUEUED, interrupted.phase)
                assertEquals(mode, interrupted.deviceAssistant)
                val resumed = interrupted.copy(phase = RunPhase.PAUSED).resumeAfterConfirmation(strict = true, extra = false)
                assertEquals(mode, resumed.deviceAssistant)
                val failed = store.save(claimed.copy(status = StudioTaskStatus.FAILED,
                    run = resumed.copy(executed = mapOf("receipt" to "previous action"))))
                val retry = store.start(failed.retryRecord())
                assertEquals(mode, retry.run!!.deviceAssistant)
                assertEquals(failed.run!!.executed, retry.run!!.executed)
                assertEquals(ApprovalMode.REQUEST, retry.run!!.approval)
                val done = store.save(retry.complete("done", scope))
                val next = store.start(done.forNext("fresh turn", scope, false).copy(run = coding.copy(deviceAssistant = !mode)))
                assertEquals(!mode, next.run!!.deviceAssistant)
                val archived = StudioTaskStore(file).tasks().associateBy { it.changeId }
                assertEquals(mode, archived.getValue(failed.changeId).run!!.deviceAssistant)
                assertEquals(mode, archived.getValue(retry.changeId).run!!.deviceAssistant)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun instructionsDoNotAdvertisePersonalToolsInCodingMode() {
        val core = linkedSetOf("device_status", "search_browser", "read_current_screen", "click_screen")
        val withAssistant = core + listOf("set_alarm", "cancel_alarm", "create_calendar_event",
            "list_calendar_events", "cancel_calendar_event")
        val existingSentence = "Use returned alarm or calendar identifiers for cancellation. "
        val default = EngineSession.deviceContext(core)
        val optIn = EngineSession.deviceContext(withAssistant)
        assertTrue(existingSentence in optIn)
        assertEquals(default, optIn.replace(existingSentence, ""))
        assertFalse("alarm" in default || "calendar" in default)
        // LinkedHashSet.reversed() is a Java 21 SequencedSet API. Unit tests also run
        // on Java 17 even when compiled by a newer JDK.
        val reversed = core.toList().asReversed().toSet()
        assertNotEquals(core.toList(), reversed.toList())
        assertEquals(default, EngineSession.deviceContext(reversed))
        assertFalse("Cancel only by the returned identifier." in aahCodingInstructions(TaskMode.PROJECT, core))
        assertTrue("Cancel only by the returned identifier." in aahCodingInstructions(TaskMode.PROJECT, withAssistant))
    }
}
