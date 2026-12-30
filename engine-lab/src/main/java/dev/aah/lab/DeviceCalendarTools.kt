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
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val AAH_LOCAL_CALENDAR_NAME = "AAH"
private const val EVENT_UID_PREFIX = "aah-calendar/"

internal data class CalendarQuery(val selection: String, val arguments: Array<String>)
internal fun calendarEventQuery(calendarId: Long, criteria: String?, arguments: Array<String>): CalendarQuery {
    val scope = "${Events.CALENDAR_ID}=? AND ${Events.UID_2445} LIKE ?"
    return CalendarQuery(if (criteria == null) scope else "$scope AND ($criteria)",
        arrayOf(calendarId.toString(), "$EVENT_UID_PREFIX%", *arguments))
}

// Agenda browsing includes tentative events, but independent proof checks still
// demand a unique confirmed timed row before reuse, recovery, or external view.
internal fun calendarAgendaQuery(calendarId: Long) = calendarEventQuery(calendarId,
    "${Events.DELETED}=0 AND ${Events.STATUS} IN (?,?)",
    arrayOf(Events.STATUS_CONFIRMED.toString(), Events.STATUS_TENTATIVE.toString()))

internal class DeviceCalendarTools(
    context: Context,
    private val requestPermission: suspend () -> Boolean,
    private val approvals: CalendarCreateApprovals = CalendarCreateApprovals(),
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
                val approved = approvals.take(arguments)
                withCalendar { create(approved) }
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

    private fun create(approved: ApprovedCalendarCreate): String {
        var calendarId = localCalendarId()
        val outcome = approved.execute(
            findExisting = { details -> calendarId?.let {
                queryEvents(it, "${Events.DELETED}=0 AND ${Events.TITLE}=? AND ${Events.DTSTART}=? AND ${Events.DTEND}=? AND ${Events.EVENT_TIMEZONE}=?",
                    arrayOf(details.title, details.start.toEpochMilli().toString(), details.end.toEpochMilli().toString(), details.zone.id))
                    .filter { row -> row.details == details }
            }.orEmpty() },
            insert = { eventId, details ->
                val id = calendarId ?: createLocalCalendar().also { calendarId = it }
                val uri = resolver.insert(Events.CONTENT_URI, ContentValues().apply {
                    put(Events.CALENDAR_ID, id)
                    put(Events.TITLE, details.title)
                    details.location?.let { put(Events.EVENT_LOCATION, it) }
                    put(Events.DTSTART, details.start.toEpochMilli())
                    put(Events.DTEND, details.end.toEpochMilli())
                    put(Events.EVENT_TIMEZONE, details.zone.id)
                    put(Events.EVENT_END_TIMEZONE, details.zone.id)
                    put(Events.STATUS, Events.STATUS_CONFIRMED)
                    put(Events.ALL_DAY, 0)
                    put(Events.UID_2445, "$EVENT_UID_PREFIX$eventId")
                }) ?: throw StudioExtensionToolException("Android 日历未确认写入")
                ContentUris.parseId(uri)
            },
            read = { id -> calendarId?.let { eventRows(it, id) }.orEmpty() },
        )
        return outcome.row.result(if (outcome.reused) "already_exists" else "created")
    }

    /** No permission prompt, calendar creation, unscoped query, or raw ID supplied by the caller. */
    suspend fun readProof(proof: CalendarEventProof): CalendarRow? = withContext(Dispatchers.IO) {
        if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return@withContext null
        calendarMutex.withLock {
            proof.readVerified { eventId -> localCalendarId()?.let { eventRows(it, eventId) }.orEmpty() }
        }
    }

    private fun list(): String {
        val events = localCalendarId()?.let { queryEvents(calendarAgendaQuery(it), limit = LIST_LIMIT + 1) }.orEmpty()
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
        val rows = eventRows(calendarId, eventId)
        if (rows.size > 1) throw StudioExtensionToolException("Android 日历包含重复的 AAH 日程编号")
        return rows.singleOrNull()?.takeUnless { it.deleted }
    }

    // Count UID matches before looking at status/deleted. A canceled duplicate is still
    // evidence that the opaque identity is not unique. Never choose the remaining active row.
    private fun eventRows(calendarId: Long, eventId: String): List<CalendarRow> =
        queryEvents(calendarId, "${Events.UID_2445}=?", arrayOf("$EVENT_UID_PREFIX$eventId"), limit = 2)


    private fun queryEvents(
        calendarId: Long,
        criteria: String? = null,
        arguments: Array<String> = emptyArray(),
        limit: Int = Int.MAX_VALUE,
    ): List<CalendarRow> = queryEvents(calendarEventQuery(calendarId, criteria, arguments), limit)

    private fun queryEvents(query: CalendarQuery, limit: Int): List<CalendarRow> {
        val cursor = resolver.query(
            Events.CONTENT_URI, EVENT_COLUMNS,
            query.selection, query.arguments,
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
                        ), confirmed = !it.isNull(7) && it.getInt(7) == Events.STATUS_CONFIRMED,
                            deleted = it.isNull(8) || it.getInt(8) != 0,
                            timed = !it.isNull(9) && it.getInt(9) == 0,
                            recurring = (10..13).any { col -> !it.getString(col).isNullOrEmpty() } ||
                                !it.isNull(14) || !it.getString(15).isNullOrEmpty() || !it.isNull(16),
                            endZoneId = it.getString(17)),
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

    private fun CalendarRow.result(status: String): String = json(status).toString()

    private fun CalendarRow.json(status: String? = null) =
        buildJsonObject {
            status?.let { put("status", it) }
            put("calendar", AAH_LOCAL_CALENDAR_NAME)
            put("event_id", eventId)
            put("title", details.title)
            details.location?.let { put("location", it) }
            put("start", details.start.atZone(details.zone).toOffsetDateTime().toString())
            put("end", details.end.atZone(details.zone).toOffsetDateTime().toString())
            put("time_zone", details.zone.id)
        }

    private companion object {
        val calendarMutex = Mutex()
        const val LIST_LIMIT = 20
        val EVENT_COLUMNS = arrayOf(
            Events._ID, Events.UID_2445, Events.TITLE, Events.EVENT_LOCATION,
            Events.DTSTART, Events.DTEND, Events.EVENT_TIMEZONE, Events.STATUS, Events.DELETED,
            Events.ALL_DAY, Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE,
            Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.ORIGINAL_INSTANCE_TIME,
            Events.EVENT_END_TIMEZONE,
        )
    }
}

private fun calendarTextSchema(maxLength: Int) = buildJsonObject {
    put("type", "string")
    put("minLength", 1)
    put("maxLength", maxLength)
}
