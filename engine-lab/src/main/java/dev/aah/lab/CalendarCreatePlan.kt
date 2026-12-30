package dev.aah.lab

import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.intOrNull

internal data class DeviceCalendarEvent(
    val title: String,
    val location: String?,
    val start: Instant,
    val end: Instant,
    val zone: ZoneId,
)

internal fun parseDeviceCalendarEvent(arguments: JsonObject, clock: Clock): DeviceCalendarEvent {
    val title = calendarText(arguments.requiredToolString("title"), "title", 120)
    val location = arguments.toolString("location")?.let { calendarText(it, "location", 200) }
    val duration = arguments["duration_minutes"]?.let {
        (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull
            ?: throw StudioExtensionToolException("duration_minutes 须为整数")
    } ?: 60
    require(duration in 1..1440) { "duration_minutes 须在 1 到 1440 分钟之间" }

    try {
        val zone = arguments.toolString("time_zone")?.let {
            require(it in ZoneId.getAvailableZoneIds() || it == "UTC") { "time_zone 须为 IANA 时区，例如 Asia/Hong_Kong" }
            ZoneId.of(it)
        } ?: clock.zone
        val date = when (val argument = arguments.requiredToolString("date")) {
            "today" -> LocalDate.now(clock.withZone(zone))
            "tomorrow" -> LocalDate.now(clock.withZone(zone)).plusDays(1)
            else -> {
                require(argument.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) { "date 须为 YYYY-MM-DD、today 或 tomorrow" }
                LocalDate.parse(argument)
            }
        }
        val time = arguments.requiredToolString("time")
        require(time.matches(Regex("[0-9]{2}:[0-9]{2}"))) { "time 须为 24 小时制 HH:mm" }
        val localStart = date.atTime(LocalTime.parse(time))
        val offsets = zone.rules.getValidOffsets(localStart)
        require(offsets.size == 1) { "所选本机时间位于夏令时切换时段，请改用明确的时间" }
        val start = localStart.toInstant(offsets.single())
        return DeviceCalendarEvent(title, location, start, start.plusSeconds(duration * 60L), zone)
    } catch (_: DateTimeException) {
        throw StudioExtensionToolException("无效的日期、时间或时区")
    }
}

// Keep the intentionally conservative global log redactor unchanged. Calendar text is a
// different sink: reject known keys, standalone key-like tokens and bearer credentials
// rather than showing a redacted preview and writing something else. Ordinary words
// such as Task-42 and desk-review contain a short "sk-" substring, not a token.
private val calendarCredential = Regex(
    "(?i)Bearer\\s+[^\\s]+|(?<![A-Za-z0-9_])sk-[A-Za-z0-9_-]+|sk-[A-Za-z0-9_-]{16,}",
)
private val calendarTimeFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm XXX", java.util.Locale.ROOT)

internal fun DeviceCalendarEvent.rangeText(): String =
    "${start.atZone(zone).format(calendarTimeFormat)} → ${end.atZone(zone).format(calendarTimeFormat)} · ${zone.id}"

/** Only this validated object can be presented for approval or installed in the one-shot gate. */
internal class CalendarApprovalPlan private constructor(val event: DeviceCalendarEvent) {
    fun previewDetails() = listOfNotNull(event.title, event.rangeText(), event.location)

    companion object {
        fun prepare(args: JsonObject, clock: Clock, knownCredentials: List<String>, sensitiveMessage: String): CalendarApprovalPlan {
            val event = parseDeviceCalendarEvent(args, clock)
            if (listOfNotNull(event.title, event.location).any { value ->
                    calendarCredential.containsMatchIn(value) ||
                        knownCredentials.any { it.isNotEmpty() && value.contains(it) } ||
                        value.contains("[credential]", ignoreCase = true)
                }) throw StudioExtensionToolException(sensitiveMessage)
            return CalendarApprovalPlan(event)
        }
    }
}

private fun calendarText(value: String, field: String, maxLength: Int): String = value.trim().also {
    // A preview must not silently strip controls that still affect the value sent to Android.
    require(it.isNotEmpty() && it.codePointCount(0, it.length) <= maxLength && it.codePoints().noneMatch { cp ->
        Character.isISOControl(cp) || cp == 0x2028 || cp == 0x2029 ||
            (Character.getType(cp) == Character.FORMAT.toInt() && cp != 0x200c && cp != 0x200d)
    }) {
        "$field 须为 1 至 $maxLength 个文本字符"
    }
}

internal fun isCalendarEventId(value: String): Boolean = try {
    UUID.fromString(value).toString() == value
} catch (_: IllegalArgumentException) {
    false
}

internal const val CREATE_CALENDAR = "create_calendar_event"
internal const val CALENDAR_RESERVED = "reserved-v1" // No provider write could have started.
internal fun calendarProofKey(operation: String) = "calendarCreate:$operation"

/** The local task journal retains no calendar title, location, times or Android provider row ID. */
@ConsistentCopyVisibility
internal data class CalendarEventProof private constructor(val eventId: String, private val signature: String) {
    fun encode() = "v1:$eventId:$signature"
    fun readVerified(read: (String) -> List<CalendarRow>): CalendarRow? = read(eventId).singleOrNull()?.takeIf {
        it.active && it.rowId > 0 && it.eventId == eventId && of(eventId, it.details) == this
    }

    companion object {
        fun of(eventId: String, details: DeviceCalendarEvent): CalendarEventProof {
            require(isCalendarEventId(eventId))
            val canonical = buildJsonArray {
                add(eventId); add(details.title); add(details.location); add(details.start.toEpochMilli())
                add(details.end.toEpochMilli()); add(details.zone.id)
            }
            return CalendarEventProof(eventId, studioDigest(canonical.toString()))
        }

        fun decode(value: String?): CalendarEventProof? {
            val parts = value?.split(':', limit = 3) ?: return null
            if (parts.size != 3 || parts[0] != "v1" || !isCalendarEventId(parts[1]) ||
                !parts[2].matches(Regex("[0-9a-f]{64}"))) return null
            return CalendarEventProof(parts[1], parts[2])
        }
    }
}

internal data class CalendarRow(
    val rowId: Long, val eventId: String, val details: DeviceCalendarEvent,
    val confirmed: Boolean, val deleted: Boolean,
) {
    val active get() = confirmed && !deleted
}
internal data class CalendarCreateOutcome(val row: CalendarRow, val reused: Boolean)

/** Holds only this run's one-shot, host-approved call. Nothing in model arguments can supply a receipt. */
internal class CalendarCreateApprovals {
    private var next: Pair<JsonObject, ApprovedCalendarCreate>? = null

    fun clear() { next = null }
    fun allow(args: JsonObject, plan: CalendarApprovalPlan, bind: (CalendarEventProof) -> Unit) {
        next = args to ApprovedCalendarCreate(plan, bind)
    }
    fun take(args: JsonObject): ApprovedCalendarCreate {
        val approval = next
        clear()
        if (approval == null || approval.first !== args) throw ToolApprovalDenied("本次日程尚未确认，请重新核对")
        return approval.second
    }
}

internal class ApprovedCalendarCreate(
    private val plan: CalendarApprovalPlan,
    private val bindBeforeWrite: (CalendarEventProof) -> Unit,
) {
    fun execute(
        findExisting: (DeviceCalendarEvent) -> List<CalendarRow>,
        insert: (String, DeviceCalendarEvent) -> Long,
        read: (String) -> List<CalendarRow>,
    ): CalendarCreateOutcome {
        val details = plan.event
        val matches = findExisting(details).filter { it.details == details }
        if (matches.isNotEmpty()) {
            // Bind first so a canceled/ambiguous candidate is not later treated as never dispatched.
            // Never settle a reused row by equality of visible fields alone: look up its exact UID
            // in the same scope and require the same unique, still-confirmed numeric row.
            if (matches.size != 1) throw TaskHold(RunPhase.REVIEW, "存在多条相同日程，请先核对，未创建新日程")
            val candidate = matches.single()
            val proof = CalendarEventProof.of(candidate.eventId, details)
            bindBeforeWrite(proof)
            try {
                check(candidate.active)
                val verified = proof.readVerified(read)
                check(verified != null && verified.rowId == candidate.rowId)
                return CalendarCreateOutcome(verified, true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw TaskHold(RunPhase.REVIEW, "原日历日程结果待核对，不会重复创建")
            }
        }
        val proof = CalendarEventProof.of(UUID.randomUUID().toString(), details)
        // This checkpoint must succeed before even creating the app's local provider calendar.
        bindBeforeWrite(proof)
        try {
            val inserted = insert(proof.eventId, details)
            val verified = proof.readVerified(read)
            check(verified != null && verified.rowId == inserted)
            return CalendarCreateOutcome(verified, false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A provider can commit and throw before returning the URI. Do not settle a normal failed result.
            throw TaskHold(RunPhase.REVIEW, "日历写入结果待核对，不会重复创建")
        }
    }
}

internal enum class CalendarViewState { READ_BACK, HANDED_OFF, LOCAL_ONLY, UNAVAILABLE }
internal data class CalendarViewResult(val state: CalendarViewState, val details: DeviceCalendarEvent? = null)

/** A read-only capability: retries cannot reach a create function. Never substitute a date/agenda URI. */
internal suspend fun viewOwnedCalendarEvent(
    proof: CalendarEventProof, open: Boolean,
    read: suspend (CalendarEventProof) -> CalendarRow?, handOff: (Long) -> Boolean,
): CalendarViewResult {
    val row = try { read(proof) }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }
    if (row == null) return CalendarViewResult(CalendarViewState.UNAVAILABLE)
    val state = when {
        !open -> CalendarViewState.READ_BACK
        handOff(row.rowId) -> CalendarViewState.HANDED_OFF
        else -> CalendarViewState.LOCAL_ONLY
    }
    return CalendarViewResult(state, row.details)
}
