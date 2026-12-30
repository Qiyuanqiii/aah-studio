package dev.aah.lab

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

/** Deterministic fake for the same read/match/insert boundary used by DeviceCalendarTools. No device or network. */
class CalendarCreateRecoveryTest {
    private val args = Json.parseToJsonElement(
        """{"title":"Synthetic study","location":"Fixture only","date":"tomorrow","time":"09:00","duration_minutes":30}"""
    ).jsonObject
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val now = Clock.fixed(Instant.parse("2026-12-30T15:59:00Z"), shanghai)
    private val afterMidnight = Clock.fixed(Instant.parse("2026-12-30T16:01:00Z"), shanghai)
    private val op = operationId(CREATE_CALENDAR, args, null)
    private val base = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.REQUEST, deviceAssistant = true,
        pending = mapOf(op to CREATE_CALENDAR)).withFacts(calendarProofKey(op) to CALENDAR_RESERVED)

    private class Provider {
        val rows = mutableMapOf<String, CalendarRow>()
        var writes = 0
        var dropAcknowledgement = false
        fun insert(id: String, details: DeviceCalendarEvent): Long {
            val rowId = 1000L + (++writes)
            rows[id] = CalendarRow(rowId, id, details)
            if (dropAcknowledgement) error("provider committed but returned no acknowledgement")
            return rowId
        }
        fun create(approved: ApprovedCalendarCreate) = approved.execute(
            { details -> rows.values.firstOrNull { it.details == details } }, ::insert, rows::get)
        fun read(proof: CalendarEventProof) = proof.readVerified(rows::get)
    }

    @Test fun lostReceiptAcrossShanghaiMidnightReconcilesOriginalOnceWithoutJanuaryWrite() = runBlocking {
        val plan = parseDeviceCalendarEvent(args, now)
        val provider = Provider().apply { dropAcknowledgement = true }
        var run = base
        val approvals = CalendarCreateApprovals()
        approvals.allow(args, plan) { proof -> run = run.withFacts(calendarProofKey(op) to proof.encode()) }
        assertThrows(TaskHold::class.java) { provider.create(approvals.take(args)) }
        assertEquals(1, provider.writes)
        // Reopening the durable run 2 minutes later: the live parser would now select January 1.
        assertEquals("2027-01-01", parseDeviceCalendarEvent(args, afterMidnight).start.atZone(shanghai).toLocalDate().toString())
        run = StudioRun.read(run.json())
        assertTrue(run.calendarViewProofs().isEmpty())
        val found = run.reconcileCalendarCreate(op) { provider.read(it) != null }
        assertEquals(CalendarRecovery.VERIFIED, found)
        run = run.settleCalendarRecovery(op, requireNotNull(found))
        assertTrue(run.pending.isEmpty())
        assertTrue(op in run.executed)
        assertThrows(TaskHold::class.java) { run.proposeCalendar(args, afterMidnight) }
        assertEquals(plan, provider.read(run.calendarViewProofs().single())?.details)
        assertEquals(Instant.parse("2026-12-31T01:00:00Z"), provider.rows.values.single().details.start)
        assertEquals(Instant.parse("2026-12-31T01:30:00Z"), provider.rows.values.single().details.end)
        assertNull(run.reconcileCalendarCreate(op) { error("nothing pending anymore") })
        assertEquals(1, provider.writes)
    }

    @Test fun sameApprovedObjectSurvivesZoneChangeAndNeverDispatchedCrashRequiresNewApproval() = runBlocking {
        val plan = parseDeviceCalendarEvent(args, now)
        val newZone = afterMidnight.withZone(ZoneId.of("America/Los_Angeles"))
        assertNotEquals(plan.start, parseDeviceCalendarEvent(args, newZone).start)
        val provider = Provider()
        val approvals = CalendarCreateApprovals()
        approvals.allow(args, plan) {}
        assertEquals(plan, provider.create(approvals.take(args)).row.details)
        assertThrows(ToolApprovalDenied::class.java) { approvals.take(args) }

        // Alternate crash before dispatch: marker survived, but approval capability did not.
        val recovered = StudioRun.read(base.json())
        val outcome = recovered.reconcileCalendarCreate(op) { error("must not touch provider") }
        assertEquals(CalendarRecovery.NEVER_DISPATCHED, outcome)
        val cleared = recovered.settleCalendarRecovery(op, requireNotNull(outcome))
        assertTrue(cleared.pending.isEmpty() && cleared.executed.isEmpty() && cleared.calendarViewProofs().isEmpty())
        assertEquals(parseDeviceCalendarEvent(args, newZone), cleared.proposeCalendar(args, newZone))
        assertThrows(ToolApprovalDenied::class.java) { CalendarCreateApprovals().take(args) }
        for (mode in ApprovalMode.entries) assertEquals(ApprovalDecision.ASK, ToolApprovalPolicy.evaluate(mode, CREATE_CALENDAR, args))
    }

    @Test fun changedMissingUnreadableAndLegacyReceiptsNeverAuthorizeAWrite() = runBlocking {
        val plan = parseDeviceCalendarEvent(args, now)
        val provider = Provider()
        lateinit var proof: CalendarEventProof
        val original = provider.create(ApprovedCalendarCreate(plan) { proof = it }).row
        val run = base.withFacts(calendarProofKey(op) to proof.encode())
        assertFalse(proof.encode().contains("Synthetic"))
        provider.rows[proof.eventId] = original.copy(details = plan.copy(title = "changed"))
        assertNull(run.reconcileCalendarCreate(op) { provider.read(it) != null })
        provider.rows.clear()
        assertNull(run.reconcileCalendarCreate(op) { provider.read(it) != null })
        for (legacy in listOf(null, "", "unrecognised", "v1:23:no")) {
            assertNull(base.withFacts(calendarProofKey(op) to legacy).reconcileCalendarCreate(op) { error("untrusted binding") })
        }
        assertNull(run.copy(deviceAssistant = false).reconcileCalendarCreate(op) { error("not opted in") })
        assertNull(run.copy(testsOnly = true).reconcileCalendarCreate(op) { error("scope narrowed") })
        assertTrue(op in run.pending && run.calendarViewProofs().isEmpty())
        assertEquals(1, provider.writes)
    }

    @Test fun repeatedViewOrMissingHandlerGetsLocalResultAndNeverWrites() = runBlocking {
        val provider = Provider()
        lateinit var proof: CalendarEventProof
        val event = provider.create(ApprovedCalendarCreate(parseDeviceCalendarEvent(args, now)) { proof = it }).row
        var handoffs = 0
        val local = viewOwnedCalendarEvent(proof, false, provider::read) { error("preview launched an app") }
        assertEquals(CalendarViewState.READ_BACK, local.state)
        repeat(2) {
            val fallback = viewOwnedCalendarEvent(proof, true, provider::read) { row ->
                assertEquals(event.rowId, row); handoffs++; false
            }
            assertEquals(CalendarViewResult(CalendarViewState.LOCAL_ONLY, event.details), fallback)
        }
        val opened = viewOwnedCalendarEvent(proof, true, provider::read) { row -> assertEquals(event.rowId, row); handoffs++; true }
        assertEquals(CalendarViewState.HANDED_OFF, opened.state)
        provider.rows.clear()
        assertEquals(CalendarViewState.UNAVAILABLE,
            viewOwnedCalendarEvent(proof, true, provider::read) { error("vanished target") }.state)
        assertEquals(CalendarViewState.UNAVAILABLE,
            viewOwnedCalendarEvent(proof, true, { throw SecurityException() }) { error("revoked target") }.state)
        assertEquals(3, handoffs)
        assertEquals(1, provider.writes)
    }

    @Test fun rejectsInvisiblePreviewReorderingAndStalePendingPlans() {
        val ambiguous = Json.parseToJsonElement("""{"title":"Study\u202e2027","date":"tomorrow","time":"09:00"}""").jsonObject
        assertThrows(IllegalArgumentException::class.java) { parseDeviceCalendarEvent(ambiguous, now) }
        assertThrows(TaskHold::class.java) { base.proposeCalendar(args, afterMidnight) }
    }

    @Test fun matchingEventBindsActualOpaqueIdAndRejectedJournalCausesZeroWrites() {
        val provider = Provider()
        val plan = parseDeviceCalendarEvent(args, now)
        assertThrows(IllegalStateException::class.java) {
            provider.create(ApprovedCalendarCreate(plan) { error("journal unavailable") })
        }
        assertEquals(0, provider.writes)
        var binding = ""
        val first = provider.create(ApprovedCalendarCreate(plan) { binding = it.encode() })
        val reused = provider.create(ApprovedCalendarCreate(plan) { assertEquals(binding, it.encode()) })
        assertFalse(first.reused)
        assertTrue(reused.reused)
        assertEquals(first.row, reused.row)
        assertEquals(1, provider.writes)
        val approvals = CalendarCreateApprovals()
        approvals.allow(args, plan) {}
        assertThrows(ToolApprovalDenied::class.java) {
            approvals.take(Json.parseToJsonElement("""{"title":"changed"}""").jsonObject)
        }
        assertThrows(ToolApprovalDenied::class.java) { approvals.take(args) }
    }
}
