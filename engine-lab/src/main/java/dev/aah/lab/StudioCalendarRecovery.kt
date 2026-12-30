package dev.aah.lab

import java.time.Clock
import kotlinx.serialization.json.JsonObject

/** Don't even present "tomorrow" as a new date for an operation with a pending or settled receipt. */
internal fun StudioRun.proposeCalendar(
    args: JsonObject, clock: Clock, knownCredentials: List<String>, sensitiveMessage: String,
): CalendarApprovalPlan {
    val id = operationId(CREATE_CALENDAR, args, null, receiptFormat)
    if (!deviceAssistant || testsOnly || id in pending || id in executed)
        throw TaskHold(RunPhase.REVIEW, "本次日程操作不可重新提交，请核对原任务回执")
    return CalendarApprovalPlan.prepare(args, clock, knownCredentials, sensitiveMessage)
}

internal enum class CalendarRecovery { NEVER_DISPATCHED, VERIFIED }

/** Legacy, unreadable, altered, missing, ambiguous and revoked targets stay pending. Never insert here. */
internal suspend fun StudioRun.reconcileCalendarCreate(
    id: String, verify: suspend (CalendarEventProof) -> Boolean,
): CalendarRecovery? {
    if (!deviceAssistant || testsOnly || pending[id] != CREATE_CALENDAR) return null
    val saved = fact(calendarProofKey(id))
    if (saved == CALENDAR_RESERVED) return CalendarRecovery.NEVER_DISPATCHED
    val proof = CalendarEventProof.decode(saved) ?: return null
    return CalendarRecovery.VERIFIED.takeIf { verify(proof) }
}

internal fun StudioRun.settleCalendarRecovery(id: String, outcome: CalendarRecovery): StudioRun {
    if (pending[id] != CREATE_CALENDAR || !deviceAssistant || testsOnly) return this
    val key = calendarProofKey(id)
    val saved = fact(key)
    return when (outcome) {
        CalendarRecovery.NEVER_DISPATCHED -> if (saved != CALENDAR_RESERVED) this else
            withFacts(key to null).copy(pending = pending - id).note("日程尚未提交，需要重新确认具体日期和时区")
        CalendarRecovery.VERIFIED -> if (CalendarEventProof.decode(saved) == null) this else {
            val receipt = "create_calendar_event · 已回读核实原日程"
            copy(pending = pending - id, executed = executed + (id to receipt)).note(receipt)
        }
    }
}

internal fun StudioRun.calendarViewProofs(): List<CalendarEventProof> =
    if (!deviceAssistant) emptyList() else executed.keys.mapNotNull { CalendarEventProof.decode(fact(calendarProofKey(it))) }.distinct()
