package dev.aah.lab

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal const val AAH_LOCAL_CALENDAR_NAME = "AAH"

internal class DeviceCalendarTools(
    context: Context,
    private val requestPermission: suspend () -> Boolean,
) {
    private val context = context.applicationContext
    private val resolver = this.context.contentResolver
    private val accountName = "${this.context.packageName}.calendar"

    fun tools(): List<AgentExtensionTool> = listOf(
        extensionTool(
            "create_calendar_event",
            "Create a timed event in the Android Calendar Provider on this device. Reuses an identical AAH event if present. " +
                "Date is YYYY-MM-DD, today, or tomorrow. Time is HH:mm in 24-hour format. " +
                "Use an IANA time zone only if specified by the user. Duration defaults to 60 minutes.",
            properties = mapOf(
                "title" to calendarTextSchema(120),
                "date" to calendarTextSchema(10),
                "time" to calendarTextSchema(5),
                "duration_minutes" to buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("maximum", 1440)
                },
                "time_zone" to calendarTextSchema(64),
                "location" to calendarTextSchema(200),
            ),
            optional = setOf("duration_minutes", "time_zone", "location"),
            execute = { arguments ->
                val event = parseDeviceCalendarEvent(arguments, Clock.systemDefaultZone())
                withCalendar { create(event) }
            },
        ),
        extensionTool(
            "list_calendar_events",
            "List recent active events created by AAH in the local Android calendar, with their cancellation IDs.",
            execute = { withCalendar { list() } },
        ),
        extensionTool(
            "cancel_calendar_event",
            "Cancel one AAH event in the local Android calendar. Use the exact event_id returned by create or list.",
            properties = mapOf("event_id" to calendarTextSchema(36)),
            execute = { arguments ->
                val id = arguments.requiredToolString("event_id")
                require(isCalendarEventId(id)) { "请输入 AAH 日历日程的有效 event_id" }
                withCalendar { cancel(id) }
            },
        ),
    )

    private suspend fun withCalendar(action: () -> String): String {
        if (!hasPermissions() && (!requestPermission() || !hasPermissions())) {
            throw StudioExtensionToolException("请授予 AAH 读取和写入 Android 日历的权限")
        }
        return withContext(Dispatchers.IO) { calendarMutex.withLock { action() } }
    }

    private fun hasPermissions() = context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
        context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun localCalendarId(): Long? {
        val cursor = resolver.query(
            Calendars.CONTENT_URI, arrayOf(Calendars._ID),
            "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=? AND ${Calendars.NAME}=? AND ${Calendars.OWNER_ACCOUNT}=?",
            arrayOf(accountName, CalendarContract.ACCOUNT_TYPE_LOCAL, accountName, accountName),
            "${Calendars._ID} ASC",
        ) ?: throw StudioExtensionToolException("Android 日历服务未返回日历列表")
        return cursor.use { if (it.moveToFirst()) it.getLong(0) else null }
    }

    private fun createLocalCalendar(): Long {
        val uri = resolver.insert(asLocalSyncAdapter(Calendars.CONTENT_URI), ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, accountName)
            put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.NAME, accountName)
            put(Calendars.CALENDAR_DISPLAY_NAME, AAH_LOCAL_CALENDAR_NAME)
            put(Calendars.CALENDAR_COLOR, 0xff396bcc.toInt())
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.OWNER_ACCOUNT, accountName)
            put(Calendars.CALENDAR_TIME_ZONE, ZoneId.systemDefault().id)
            put(Calendars.VISIBLE, 1)
            put(Calendars.SYNC_EVENTS, 1)
        }) ?: throw StudioExtensionToolException("无法创建 AAH 本机日历")
        val calendarId = ContentUris.parseId(uri)
        if (localCalendarId() != calendarId) throw StudioExtensionToolException("无法确认 AAH 本机日历已创建")
        return calendarId
    }

    private fun create(details: DeviceCalendarEvent): String {
        val calendarId = localCalendarId() ?: createLocalCalendar()
        val matches = queryEvents(
            calendarId,
            "${Events.TITLE}=? AND ${Events.DTSTART}=? AND ${Events.DTEND}=? AND ${Events.EVENT_TIMEZONE}=?",
            arrayOf(details.title, details.start.toEpochMilli().toString(), details.end.toEpochMilli().toString(), details.zone.id),
        )
        matches.firstOrNull { it.details == details }?.let { return it.result("already_exists") }

        val eventId = UUID.randomUUID().toString()
        val uri = resolver.insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, calendarId)
            put(Events.TITLE, details.title)
            details.location?.let { put(Events.EVENT_LOCATION, it) }
            put(Events.DTSTART, details.start.toEpochMilli())
            put(Events.DTEND, details.end.toEpochMilli())
            put(Events.EVENT_TIMEZONE, details.zone.id)
            put(Events.STATUS, Events.STATUS_CONFIRMED)
            put(Events.UID_2445, "$EVENT_UID_PREFIX$eventId")
        }) ?: throw StudioExtensionToolException("Android 日历未创建日程")
        val created = findEvent(calendarId, eventId)
        if (created == null || created.rowId != ContentUris.parseId(uri) || created.details != details) {
            throw StudioExtensionToolException("Android 日历返回的日程与请求不一致")
        }
        return created.result("created")
    }

    private fun list(): String {
        val events = localCalendarId()?.let { queryEvents(it, limit = LIST_LIMIT + 1) }.orEmpty()
        return buildJsonObject {
            put("status", "listed")
            put("calendar", AAH_LOCAL_CALENDAR_NAME)
            put("events", buildJsonArray { events.take(LIST_LIMIT).forEach { add(it.json()) } })
            put("truncated", events.size > LIST_LIMIT)
        }.toString()
    }

    private fun cancel(eventId: String): String {
        val calendarId = localCalendarId()
        val event = calendarId?.let { findEvent(it, eventId) }
        if (calendarId == null || event == null) return buildJsonObject {
            put("status", "already_absent")
            put("event_id", eventId)
            put("calendar", AAH_LOCAL_CALENDAR_NAME)
        }.toString()

        val deleted = resolver.delete(
            asLocalSyncAdapter(Events.CONTENT_URI),
            "${Events._ID}=? AND ${Events.CALENDAR_ID}=? AND ${Events.UID_2445}=?",
            arrayOf(event.rowId.toString(), calendarId.toString(), "$EVENT_UID_PREFIX$eventId"),
        )
        if (findEvent(calendarId, eventId) != null) throw StudioExtensionToolException("无法确认 Android 日历日程已取消")
        return event.result(if (deleted == 1) "cancelled" else "already_absent")
    }

    private fun findEvent(calendarId: Long, eventId: String): CalendarRow? {
        val rows = queryEvents(calendarId, "${Events.UID_2445}=?", arrayOf("$EVENT_UID_PREFIX$eventId"), limit = 2)
        if (rows.size > 1) throw StudioExtensionToolException("Android 日历包含重复的 AAH 日程编号")
        return rows.singleOrNull()
    }

    private fun queryEvents(
        calendarId: Long,
        criteria: String? = null,
        arguments: Array<String> = emptyArray(),
        limit: Int = Int.MAX_VALUE,
    ): List<CalendarRow> {
        val scope = "${Events.CALENDAR_ID}=? AND ${Events.UID_2445} LIKE ? AND ${Events.DELETED}=0"
        val cursor = resolver.query(
            Events.CONTENT_URI, EVENT_COLUMNS,
            if (criteria == null) scope else "$scope AND ($criteria)",
            arrayOf(calendarId.toString(), "$EVENT_UID_PREFIX%", *arguments),
            "${Events.DTSTART} DESC, ${Events._ID} DESC",
        ) ?: throw StudioExtensionToolException("Android 日历服务未返回日程")
        return cursor.use {
            buildList {
                while (size < limit && it.moveToNext()) {
                    val uid = it.getString(1)
                    val eventId = uid.removePrefix(EVENT_UID_PREFIX)
                    if (uid.startsWith(EVENT_UID_PREFIX) && isCalendarEventId(eventId)) add(
                        CalendarRow(it.getLong(0), eventId, DeviceCalendarEvent(
                            title = it.getString(2).orEmpty(),
                            location = it.getString(3)?.ifEmpty { null },
                            start = Instant.ofEpochMilli(it.getLong(4)),
                            end = Instant.ofEpochMilli(it.getLong(5)),
                            zone = ZoneId.of(it.getString(6)),
                        )),
                    )
                }
            }
        }
    }

    private fun asLocalSyncAdapter(uri: Uri): Uri = uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(Calendars.ACCOUNT_NAME, accountName)
        .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        .build()

    private data class CalendarRow(val rowId: Long, val eventId: String, val details: DeviceCalendarEvent) {
        fun result(status: String): String = json(status).toString()

        fun json(status: String? = null) = buildJsonObject {
            status?.let { put("status", it) }
            put("calendar", AAH_LOCAL_CALENDAR_NAME)
            put("event_id", eventId)
            put("title", details.title)
            details.location?.let { put("location", it) }
            put("start", details.start.atZone(details.zone).toOffsetDateTime().toString())
            put("end", details.end.atZone(details.zone).toOffsetDateTime().toString())
            put("time_zone", details.zone.id)
        }
    }

    private companion object {
        val calendarMutex = Mutex()
        const val EVENT_UID_PREFIX = "aah-calendar/"
        const val LIST_LIMIT = 20
        val EVENT_COLUMNS = arrayOf(
            Events._ID, Events.UID_2445, Events.TITLE, Events.EVENT_LOCATION,
            Events.DTSTART, Events.DTEND, Events.EVENT_TIMEZONE,
        )
    }
}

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

private fun calendarTextSchema(maxLength: Int) = buildJsonObject {
    put("type", "string")
    put("minLength", 1)
    put("maxLength", maxLength)
}

private fun calendarText(value: String, field: String, maxLength: Int): String = value.trim().also {
    require(it.isNotEmpty() && it.codePointCount(0, it.length) <= maxLength && it.none(Char::isISOControl)) {
        "$field 须为 1 至 $maxLength 个文本字符"
    }
}

private fun isCalendarEventId(value: String): Boolean = try {
    UUID.fromString(value).toString() == value
} catch (_: IllegalArgumentException) {
    false
}
