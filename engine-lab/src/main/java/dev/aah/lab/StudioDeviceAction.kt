package dev.aah.lab

import java.time.DateTimeException
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Projection of the main host's registered device tools. Never parse saved logs, messages,
 * screen contents or model-provided tool calls to construct these records. Only the returned
 * closed kind/state pair enters the existing public work store, not app names or personal data.
 */
internal enum class StudioDeviceAction(val tool: String, val kind: StudioPublicWorkKind) {
    OPEN("launch_app", StudioPublicWorkKind.DEVICE_OPEN),
    CLICK("click_screen", StudioPublicWorkKind.DEVICE_CLICK),
    SET_ALARM("set_alarm", StudioPublicWorkKind.DEVICE_SET_ALARM),
    CANCEL_ALARM("cancel_alarm", StudioPublicWorkKind.DEVICE_CANCEL_ALARM),
    ADD_EVENT("create_calendar_event", StudioPublicWorkKind.DEVICE_ADD_EVENT),
    CANCEL_EVENT("cancel_calendar_event", StudioPublicWorkKind.DEVICE_CANCEL_EVENT);

    companion object {
        private val byTool = entries.associateBy { it.tool }
        fun registered(name: String, hostTools: Set<String>): StudioDeviceAction? =
            if (name in hostTools) byTool[name] else null
    }

    fun hostOutcome(envelope: JsonObject?): StudioTimelineState {
        if (envelope == null) return unknown
        if (envelope["scopeChanged"] == JsonPrimitive(true)) return StudioTimelineState.CANCELLED
        if ("scopeChanged" in envelope && envelope["scopeChanged"] != JsonPrimitive(false)) return unknown
        when (envelope["success"]) {
            JsonPrimitive(false) -> return StudioTimelineState.FAILED
            JsonPrimitive(true) -> Unit
            else -> return unknown
        }
        val item = (envelope["contentItems"] as? JsonArray)?.singleOrNull() as? JsonObject ?: return unknown
        if (item["type"] != JsonPrimitive("inputText")) return unknown
        val payload = item.stringValue("text")?.takeIf { it.length <= 16 * 1024 } ?: return unknown
        val receipt = try { Json.parseToJsonElement(payload) as? JsonObject } catch (_: IllegalArgumentException) { null }
            ?: return unknown
        return when (this) {
            OPEN, CLICK -> screenOutcome(receipt)
            SET_ALARM, CANCEL_ALARM -> alarmOutcome(receipt)
            ADD_EVENT, CANCEL_EVENT -> calendarOutcome(receipt)
        }
    }

    private fun screenOutcome(r: JsonObject): StudioTimelineState {
        if (r.stringValue("app")?.matches(packageName) != true ||
            r["returned_to_aah"] !in booleanValues) return unknown
        val common = setOf("status", "app", "returned_to_aah")
        return when (this) {
            OPEN -> if (r.keys != common) unknown else when (r.stringValue("status")) {
                "OPENED" -> verified
                "HANDED_OFF" -> if (r["returned_to_aah"] == JsonPrimitive(false)) submitted else unknown
                else -> unknown // OPEN_NOT_VERIFIED is not evidence of a handoff or failure.
            }
            CLICK -> when {
                !r.validLabel("clicked") -> unknown
                r.keys == common + "clicked" && r.stringValue("status") == "CLICK_SUBMITTED" -> submitted
                r.keys == common + setOf("clicked", "observed") && r.stringValue("status") == "VERIFIED" &&
                    r.validLabel("observed") -> verified
                else -> unknown
            }
            else -> unknown
        }
    }

    private fun alarmOutcome(r: JsonObject): StudioTimelineState {
        val fields = setOf("status", "verified", "alarm_id", "time", "clock_label", "message")
        if (r.keys != fields && r.keys != fields + "verification") return unknown
        val id = r.stringValue("alarm_id")?.takeIf(uuid::matches) ?: return unknown
        val clockLabel = r.stringValue("clock_label") ?: return unknown
        if (clockLabel != "AAH-$id" && !clockLabel.startsWith("AAH-$id ")) return unknown
        if (r.stringValue("time")?.matches(alarmTime) != true || r.stringValue("message") == null) return unknown
        val status = r.stringValue("status")
        val evidence = r.stringValue("verification")
        if (r["verified"] == JsonPrimitive(false) && "verification" !in r)
            return if (this == CANCEL_ALARM && status == "manual_confirmation_required") attention else unknown
        if (r["verified"] != JsonPrimitive(true)) return unknown
        return when {
            this == SET_ALARM && status == "scheduled" && evidence in clockEvidence -> verified
            // The global next-alarm slot can change when another alarm or schedule changes.
            // That is not proof that this exact labelled alarm is now inactive.
            this == CANCEL_ALARM && status == "cancelled" && evidence == "clock_alarm_row" -> verified
            this == CANCEL_ALARM && status == "already_inactive" && evidence == "clock_alarm_row" -> verified
            this == SET_ALARM && status == "inactive" && evidence == "clock_alarm_row" -> attention
            else -> unknown
        }
    }

    private fun calendarOutcome(r: JsonObject): StudioTimelineState {
        if (r.stringValue("calendar") != AAH_LOCAL_CALENDAR_NAME ||
            r.stringValue("event_id")?.matches(uuid) != true) return unknown
        val status = r.stringValue("status")
        if (this == CANCEL_EVENT && status == "already_absent" && r.keys == setOf("status", "calendar", "event_id"))
            return verified
        val fields = setOf("status", "calendar", "event_id", "title", "start", "end", "time_zone")
        if ((r.keys != fields && r.keys != fields + "location") || r.stringValue("title").isNullOrBlank()) return unknown
        if ("location" in r && r.stringValue("location") == null) return unknown
        val start = r.stringValue("start") ?: return unknown
        val end = r.stringValue("end") ?: return unknown
        val zone = r.stringValue("time_zone") ?: return unknown
        val validTimes = try {
            val a = OffsetDateTime.parse(start)
            val b = OffsetDateTime.parse(end)
            val rules = ZoneId.of(zone).rules
            a.isBefore(b) && a.offset == rules.getOffset(a.toInstant()) && b.offset == rules.getOffset(b.toInstant())
        } catch (_: DateTimeException) { false }
        return if (validTimes && (this == ADD_EVENT && status in setOf("created", "already_exists") ||
                this == CANCEL_EVENT && status in setOf("cancelled", "already_absent"))) verified else unknown
    }
}

private fun JsonObject.stringValue(field: String) =
    (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.validLabel(field: String) =
    stringValue(field)?.let { it.isNotBlank() && it.length <= 160 && it.none(Char::isISOControl) } == true

private val booleanValues = setOf(JsonPrimitive(false), JsonPrimitive(true))
private val clockEvidence = setOf("android_next_alarm", "clock_alarm_row")
private val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
private val packageName = Regex("(?:android|[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+)")
private val alarmTime = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
private val verified = StudioTimelineState.PASSED
private val submitted = StudioTimelineState.SUBMITTED
private val attention = StudioTimelineState.NEEDS_ATTENTION
private val unknown = StudioTimelineState.UNCONFIRMED

internal val StudioPublicWorkKind.isDeviceAction: Boolean
    get() = this in deviceKinds
private val deviceKinds = StudioDeviceAction.entries.map { it.kind }.toSet()

internal val StudioPublicWorkState.isAttemptOutcome: Boolean
    get() = !pending && this != StudioPublicWorkState.OBSERVED && this != StudioPublicWorkState.SUBMITTED

internal fun StudioPublicWorkState.isStoredStepFor(kind: StudioPublicWorkKind): Boolean =
    !pending && when (this) {
        StudioPublicWorkState.OBSERVED -> kind == StudioPublicWorkKind.VERIFY_UI
        StudioPublicWorkState.SUBMITTED -> kind == StudioPublicWorkKind.DEVICE_OPEN || kind == StudioPublicWorkKind.DEVICE_CLICK
        else -> true
    }
