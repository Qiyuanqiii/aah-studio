package dev.aah.lab

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** No DeviceScreenTools, Android handlers, providers or model calls: this is host display evidence. */
class StudioDeviceActionTest {
    private val unknown = StudioTimelineState.UNCONFIRMED
    private val verified = StudioTimelineState.PASSED
    private val handoff = StudioTimelineState.SUBMITTED
    private val attention = StudioTimelineState.NEEDS_ATTENTION
    private val id = "7f55c632-3d59-490e-95fb-2a33fc23785b"
    private val privateLabel = "do-not-save-this-label"

    private fun json(s: String) = Json.parseToJsonElement(s).jsonObject
    private fun envelope(s: String, ok: Boolean = true) = buildJsonObject {
        put("success", ok)
        putJsonArray("contentItems") { addJsonObject { put("type", "inputText"); put("text", s) } }
    }
    private fun screen(status: String, tail: String = "", returned: Boolean = false) =
        """{"status":"$status","app":"org.example.privateapp","returned_to_aah":$returned$tail}"""
    private fun alarm(status: String, isVerified: Boolean, verification: String? = null) = buildJsonObject {
        put("status", status); put("verified", isVerified); put("alarm_id", id); put("time", "07:09")
        put("clock_label", "AAH-$id $privateLabel"); put("message", "scheduled VERIFIED manual_confirmation_required")
        if (verification != null) put("verification", verification)
    }.toString()
    private fun event(status: String) =
        """{"status":"$status","event_id":"$id","calendar":"AAH","title":"$privateLabel","start":"2026-12-30T11:00+08:00","end":"2026-12-30T12:00+08:00","time_zone":"Asia/Shanghai"}"""
    private fun StudioDeviceAction.check(expected: StudioTimelineState, s: String) =
        assertEquals("$this: $s", expected, hostOutcome(envelope(s)))

    @Test fun onlyTheMainHostsRegisteredToolsAreEligible() {
        val registered = setOf("launch_app", "read_current_screen", "mcp_call_tool", "arbitrary")
        assertEquals(StudioDeviceAction.OPEN, StudioDeviceAction.registered("launch_app", registered))
        assertNull(StudioDeviceAction.registered("launch_app", emptySet()))
        for (name in listOf("set_alarm", "read_current_screen", "mcp_call_tool", "arbitrary"))
            assertNull(StudioDeviceAction.registered(name, registered))
        assertEquals("调用工具", studioToolTimelineLabel("launch_app")) // An unbound same-named tool stays generic.
    }

    @Test fun openingAndForwardingAreDifferentAndWrongReceiptsFailClosed() {
        StudioDeviceAction.OPEN.run {
            check(verified, screen("OPENED", returned = true))
            check(handoff, screen("HANDED_OFF"))
            check(unknown, screen("OPEN_NOT_VERIFIED"))
            check(unknown, screen("HANDED_OFF", returned = true))
            check(unknown, screen("OPENED", ""","observed":"OK""""))
            check(unknown, """{"status":"OPENED"}""")
            check(unknown, screen("OPENED").replace("org.example.privateapp", "A\u202E app"))
            check(unknown, screen("OPENED").replace("false", "\"false\""))
            check(unknown, "The tool says VERIFIED: " + screen("OPENED"))
        }
    }

    @Test fun submittedTapIsNotAVerifiedChange() {
        val clicked = ""","clicked":"$privateLabel""""
        StudioDeviceAction.CLICK.run {
            check(handoff, screen("CLICK_SUBMITTED", clicked))
            check(verified, screen("VERIFIED", clicked + ""","observed":"Expected""""))
            check(unknown, screen("VERIFIED", clicked))
            check(unknown, screen("CLICK_SUBMITTED", clicked + ""","observed":"Expected""""))
            check(unknown, screen("VERIFIED", clicked + ""","observed":42"""))
            check(unknown, screen("OPENED"))
        }
    }

    @Test fun clockChecksEvidenceAndDoesNotPromoteLogMessages() {
        StudioDeviceAction.SET_ALARM.run {
            check(verified, alarm("scheduled", true, "android_next_alarm"))
            check(verified, alarm("scheduled", true, "clock_alarm_row"))
            check(attention, alarm("inactive", true, "clock_alarm_row"))
            check(unknown, alarm("unverified", false))
            check(unknown, alarm("scheduled", true, "inferred"))
            check(unknown, alarm("scheduled", false, "clock_alarm_row"))
            check(unknown, alarm("scheduled", true, "clock_alarm_row").replace("07:09", "24:00"))
            check(unknown, alarm("cancelled", true, "clock_alarm_row"))
        }
        StudioDeviceAction.CANCEL_ALARM.run {
            check(verified, alarm("already_inactive", true, "clock_alarm_row"))
            check(unknown, alarm("cancelled", true, "android_next_alarm"))
            check(verified, alarm("cancelled", true, "clock_alarm_row"))
            check(unknown, alarm("already_inactive", true, "android_next_alarm"))
            check(attention, alarm("manual_confirmation_required", false))
            check(unknown, alarm("manual_confirmation_required", true, "clock_alarm_row"))
            check(unknown, alarm("unverified", false))
        }
    }

    @Test fun calendarReadbackConfirmsDesiredStateNotNecessarilyANewWrite() {
        val absent = """{"status":"already_absent","event_id":"$id","calendar":"AAH"}"""
        StudioDeviceAction.ADD_EVENT.run {
            check(verified, event("created")); check(verified, event("already_exists"))
            check(unknown, event("cancelled")); check(unknown, absent)
            check(unknown, event("created").replace("AAH", "other")); check(unknown, event("created").replace(id, "abc"))
            check(unknown, event("created").replace("12:00", "10:00"))
            check(unknown, event("created").replace("Asia/Shanghai", "Fake/Zone"))
        }
        StudioDeviceAction.CANCEL_EVENT.run {
            check(verified, event("cancelled")); check(verified, absent); check(verified, event("already_absent"))
            check(unknown, event("created")); check(unknown, absent.replace("already_absent", "cancelled"))
        }
    }

    @Test fun failedStoppedMissingMalformedOrSpoofedEnvelopeCannotBecomeVerified() {
        val ok = envelope(screen("OPENED"))
        StudioDeviceAction.OPEN.run {
            assertEquals(unknown, hostOutcome(null))
            assertEquals(StudioTimelineState.FAILED, hostOutcome(envelope(screen("OPENED"), false)))
            assertEquals(StudioTimelineState.CANCELLED, hostOutcome(JsonObject(ok + ("scopeChanged" to JsonPrimitive(true)))))
            for (bad in listOf(json("""{"success":"true","status":"OPENED"}"""),
                JsonObject(ok + ("scopeChanged" to JsonPrimitive("true"))),
                JsonObject(ok + ("contentItems" to JsonArray(listOf(ok["contentItems"]!!, ok["contentItems"]!!)))),
                json(ok.toString().replace("inputText", "image")),
                envelope("x".repeat(17000)), envelope("invalid json"))) assertEquals(unknown, hostOutcome(bad))
        }
    }

    @Test fun liveCheckpointAndColdRestoreShareTheSameClosedVocabularyWithoutLeakingOrRunningAnything() {
        val timeline = StudioTaskTimeline()
        val action = StudioDeviceAction.OPEN
        val row = timeline.begin(action.kind.title, StudioTimelineState.RUNNING)
        val live = StudioPublicWorkAttempt.capture(1, timeline.state.value.rows, showPending = true)
        val cold = StudioPublicWorkAttempt.capture(1, timeline.state.value.rows)
        assertEquals(StudioPublicWorkState.RUNNING, live.steps.single().state)
        assertEquals(StudioPublicWorkState.UNCONFIRMED, cold.steps.single().state)
        assertTrue(timeline.finish(row, action.hostOutcome(envelope(screen("HANDED_OFF"))), privateLabel))
        val settled = StudioPublicWorkAttempt.capture(1, timeline.state.value.rows)
        val merged = listOf(cold).retainingWorkAttempt(settled)
        assertEquals(merged, merged.retainingWorkAttempt(live))
        val wire = merged.publicWorkJson()
        repeat(4) { assertEquals(merged, wire.readPublicWork()) }
        val step = wire[0].jsonObject["steps"]!!.jsonArray[0].jsonObject
        assertEquals(setOf("id", "kind", "state"), step.keys)
        assertEquals("SUBMITTED", step["state"]!!.jsonPrimitive.content)
        for (privateValue in listOf("org.example.privateapp", privateLabel, "HANDED_OFF")) assertFalse(wire.toString().contains(privateValue))
        assertFalse(timeline.finish(row, verified)) // Rendering/reload cannot settle a completed action a second time.
        assertFalse(StudioPublicWorkState.SUBMITTED.isAttemptOutcome)
        assertFalse(StudioPublicWorkState.SUBMITTED.isStoredStepFor(StudioPublicWorkKind.GENERIC_TOOL))
        assertTrue(wire.toString().replace("DEVICE_OPEN", "GENERIC_TOOL").let { Json.parseToJsonElement(it).readPublicWork().isEmpty() })
        val legacy = """[{"attempt":1,"steps":[{"id":1,"kind":"GENERIC_TOOL","state":"PASSED"}]}]"""
        assertFalse(Json.parseToJsonElement(legacy).readPublicWork().single().steps.single().kind.isDeviceAction)
    }

    @Test fun latestDeviceRowSurvivesLongRollingWorkAndIgnoresOlderCompletions() {
        val timeline = StudioTaskTimeline()
        val old = timeline.begin(StudioDeviceAction.OPEN.kind.title, StudioTimelineState.RUNNING)
        val newest = timeline.begin(StudioDeviceAction.CLICK.kind.title, StudioTimelineState.RUNNING)
        for (step in 0 until MAX_WORK_STEPS + 10) {
            val row = timeline.begin("读取工程文件", StudioTimelineState.RUNNING)
            assertTrue(timeline.finish(row, verified))
        }
        assertTrue(timeline.finish(old, verified))
        val rows = timeline.state.value.rows
        assertEquals(MAX_WORK_STEPS, rows.size)
        assertTrue(rows.any { it.id == newest })
        assertTrue(timeline.finish(newest, handoff))
        timeline.close(verified)
        val attempt = StudioPublicWorkAttempt.capture(1, timeline.state.value.rows, StudioPublicWorkState.PASSED)
        val last = attempt.steps.last { it.kind.isDeviceAction }
        assertEquals(newest, last.id)
        assertEquals(StudioPublicWorkState.SUBMITTED, last.state)
        assertEquals(attempt, listOf(attempt).publicWorkJson().readPublicWork().single())
        val next = StudioPublicWorkAttempt.capture(1,
            (100L..140L).map { StudioTimelineEntry(it, "读取工程文件", verified) })
        val earlier = attempt.copy(outcome = null)
        val merged = listOf(earlier).retainingWorkAttempt(next).single()
        assertEquals(MAX_WORK_STEPS, merged.steps.size)
        assertEquals(last, merged.steps.last { it.kind.isDeviceAction })
        assertEquals(merged, listOf(merged).publicWorkJson().readPublicWork().single())
    }

    @Test fun fullCaptureRetainsMostRecentDeviceEvenWhenItIsOutsideOrdinaryTail() {
        val rows = listOf(StudioTimelineEntry(1, StudioDeviceAction.OPEN.kind.title, verified),
            StudioTimelineEntry(2, StudioDeviceAction.SET_ALARM.kind.title, attention)) +
            (3L..45L).map { StudioTimelineEntry(it, "读取工程文件", verified) }
        val captured = StudioPublicWorkAttempt.capture(1, rows)
        assertEquals(MAX_WORK_STEPS, captured.steps.size)
        assertEquals(listOf(2L), captured.steps.filter { it.kind.isDeviceAction }.map { it.id })
        assertEquals(StudioPublicWorkState.BLOCKED, captured.steps.first().state)
        assertEquals(captured, listOf(captured).publicWorkJson().readPublicWork().single())
    }
}
