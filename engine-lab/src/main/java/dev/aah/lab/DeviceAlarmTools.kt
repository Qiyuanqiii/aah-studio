package dev.aah.lab

import android.app.AlarmManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.AlarmClock
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import java.text.DateFormatSymbols
import java.time.ZonedDateTime
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal class DeviceAlarmTools(private val activity: ComponentActivity) {
    private val receipts = activity.getSharedPreferences("device-alarm-receipts", Context.MODE_PRIVATE)
    private val alarms = activity.getSystemService(AlarmManager::class.java)
    private val operations = Mutex()

    fun tools(): List<AgentExtensionTool> = listOf(
        extensionTool(
            name = "set_alarm",
            description = "Set a one-time alarm in Android Clock at the next occurrence of a local 24-hour time. " +
                "Returns an alarm_id for cancellation. Repeating the same time and label rechecks the tracked alarm. " +
                "Report the alarm as set when status is scheduled and verified is true.",
            properties = mapOf("hour" to hourSchema, "minute" to minuteSchema, "label" to buildJsonObject {
                put("type", "string")
                put("minLength", 1)
                put("maxLength", MAX_ALARM_LABEL_LENGTH)
            }),
            optional = setOf("label"),
        ) { arguments ->
            val time = parseAlarmTime(arguments, setOf("label"))
            val label = parseAlarmLabel(arguments)
            operations.withLock { setAlarm(time, label) }
        },
        extensionTool(
            name = "cancel_alarm",
            description = "Cancel one alarm created by set_alarm. Use its alarm_id, or specify hour and minute if " +
                "they identify a single AAH alarm. Omit both selectors only when there is one tracked alarm. " +
                "Check the verified field before saying the alarm was canceled.",
            properties = mapOf("alarm_id" to buildJsonObject {
                put("type", "string")
                put("pattern", ALARM_ID.pattern)
            }, "hour" to hourSchema, "minute" to minuteSchema),
            optional = setOf("alarm_id", "hour", "minute"),
        ) { arguments -> operations.withLock { cancelAlarm(arguments) } },
    )

    private suspend fun setAlarm(time: DeviceAlarmTime, label: String?): String {
        val existing = activeReceipts().filter { it.time == time && it.label == label }
        check(existing.size <= 1) { "More than one AAH alarm is tracked for this time and label." }
        existing.singleOrNull()?.let { receipt ->
            return observeAlarm(receipt, "AAH has a record of the earlier request. Clock did not expose its current state.")
        }
        val target = clockHandler(AlarmClock.ACTION_SET_ALARM) ?: error("No Android Clock app can set alarms.")
        val triggerAt = time.nextOccurrence().toInstant().toEpochMilli()
        val receipt = AlarmReceipt(UUID.randomUUID().toString(), time, label, target.packageName, triggerAt)
        val intent = clockIntent(AlarmClock.ACTION_SET_ALARM, target)
            .putExtra(AlarmClock.EXTRA_HOUR, time.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, time.minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, receipt.clockLabel)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val before = nextAlarm()
        submitAlarm(receipt, intent)
        if ((before == null || before.triggerAt > triggerAt) && awaitCondition { nextAlarm() == NextAlarm(triggerAt, target.packageName) }) {
            return receipt.result("scheduled", "Android reported the requested time as the next Clock alarm.", "android_next_alarm")
        }
        return observeAlarm(receipt, "AAH submitted the request to Clock. Its alarm state could not be observed.")
    }

    private suspend fun observeAlarm(receipt: AlarmReceipt, unverifiedMessage: String): String {
        val target = clockHandler(AlarmClock.ACTION_SHOW_ALARMS, receipt.clockPackage)
        if (target == null || !usesMiuiClock(target) || GuiVerificationService.connected.value == null || !awaitForeground()) {
            return receipt.result("unverified", unverifiedMessage)
        }
        val clock24Hour = DateFormat.is24HourFormat(activity)
        val amPm = DateFormatSymbols(activity.resources.configuration.locales[0]).amPmStrings[receipt.time.hour / 12]
        fun state(nodes: List<DeviceScreenNode>) = miuiAlarmState(nodes, receipt.clockLabel, receipt.time, clock24Hour, amPm)

        val outcome = DeviceScreenTools.openAndCheck(
            activity, clockIntent(AlarmClock.ACTION_SHOW_ALARMS, target), target.packageName,
        ) { nodes -> state(nodes) != null }
        return when (state(outcome.nodes)) {
            true -> receipt.result("scheduled", "Clock shows the alarm enabled at the requested time.", "clock_alarm_row")
            false -> receipt.result("inactive", "Clock shows the alarm switched off at the requested time.", "clock_alarm_row")
            null -> receipt.result("unverified", unverifiedMessage)
        }
    }

    private suspend fun submitAlarm(receipt: AlarmReceipt, intent: Intent) = withContext(Dispatchers.Main.immediate) {
        check(inForeground()) { "Return to AAH before setting an alarm." }
        var submitted = false
        try {
            withContext(Dispatchers.IO) {
                check(receipts.edit().putString(receipt.id, receipt.toJson().toString()).commit()) {
                    "Could not save the alarm's cancellation ID."
                }
            }
            currentCoroutineContext().ensureActive()
            check(inForeground()) { "Return to AAH before setting an alarm." }
            activity.startActivity(intent)
            submitted = true
        } catch (_: ActivityNotFoundException) {
            error("The Clock alarm handler is no longer available.")
        } catch (_: SecurityException) {
            error("Android denied access to the Clock alarm handler.")
        } finally {
            if (!submitted) forget(receipt)
        }
    }

    private suspend fun cancelAlarm(arguments: JsonObject): String {
        require(arguments.keys.all { it in setOf("alarm_id", "hour", "minute") }) { "Unexpected alarm arguments." }
        val id = arguments["alarm_id"]?.let {
            require(it is JsonPrimitive && it.isString && ALARM_ID.matches(it.content)) { "Use an alarm_id returned by set_alarm." }
            require(arguments.size == 1) { "Select the alarm by ID or by time." }
            it.content
        }
        val time = if ("hour" in arguments || "minute" in arguments) parseAlarmTime(arguments) else null
        val matches = activeReceipts().filter { (id == null || it.id == id) && (time == null || it.time == time) }
        require(matches.isNotEmpty()) { "No matching AAH alarm is tracked." }
        require(matches.size == 1) { "More than one AAH alarm matches. Use its alarm_id." }
        val receipt = matches.single()
        val dismiss = clockHandler(AlarmClock.ACTION_DISMISS_ALARM, receipt.clockPackage)
        // Xiaomi's dismissal handler opens the alarm list. Its switch is the actual cancellation control.
        return if (dismiss != null && !usesMiuiClock(dismiss)) {
            dismissWithClock(receipt, dismiss)
        } else {
            disableInClock(receipt)
        }
    }

    private suspend fun dismissWithClock(receipt: AlarmReceipt, target: ComponentName): String {
        val before = nextAlarm()
        val intent = clockIntent(AlarmClock.ACTION_DISMISS_ALARM, target)
            .putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_LABEL)
            .putExtra(AlarmClock.EXTRA_MESSAGE, receipt.clockLabel)
        DeviceScreenTools.openAndCheck(activity, intent, target.packageName)
        val wasNext = before == NextAlarm(receipt.triggerAt, receipt.clockPackage)
        if (wasNext && awaitCondition {
                val next = nextAlarm()
                System.currentTimeMillis() < receipt.triggerAt && (next == null || next.triggerAt > receipt.triggerAt)
            }) {
            forget(receipt)
            return receipt.result("cancelled", "Android stopped reporting the scheduled Clock alarm.", "android_next_alarm")
        }
        return receipt.result("unverified", "AAH submitted the cancellation to Clock. Its alarm state could not be observed.")
    }

    private suspend fun disableInClock(receipt: AlarmReceipt): String {
        val target = clockHandler(AlarmClock.ACTION_SHOW_ALARMS, receipt.clockPackage)
            ?: error("The Clock app that received this alarm does not expose its alarm list.")
        if (!usesMiuiClock(target) || GuiVerificationService.connected.value == null) {
            return receipt.result("manual_confirmation_required", "Open Clock and turn off the alarm with the exact Clock label.")
        }
        val outcome = DeviceScreenTools.openAndCheck(
            activity, clockIntent(AlarmClock.ACTION_SHOW_ALARMS, target), target.packageName,
            act = { nodes -> miuiAlarmSwitch(nodes, receipt.clockLabel)?.takeIf { it.checked == true && it.clickable }?.path },
        ) { nodes -> miuiAlarmSwitch(nodes, receipt.clockLabel)?.checked == false }
        if (outcome.verified) {
            forget(receipt)
            return receipt.result(
                if (outcome.acted) "cancelled" else "already_inactive", "Clock shows this alarm switched off.", "clock_alarm_row",
            )
        }
        return receipt.result("unverified", "Clock did not show an inactive row with this exact label.")
    }

    private fun clockHandler(action: String, packageName: String? = null): ComponentName? {
        val intent = Intent(action).setPackage(packageName)
        val info = activity.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
            ?: return null
        if (!info.exported || info.packageName == "android" || info.packageName == activity.packageName) return null
        return ComponentName(info.packageName, info.name)
    }

    private fun clockIntent(action: String, target: ComponentName) = Intent(action)
        .setComponent(target)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun nextAlarm(): NextAlarm? = alarms?.nextAlarmClock?.let { NextAlarm(it.triggerTime, it.showIntent?.creatorPackage) }

    private suspend fun awaitCondition(predicate: () -> Boolean): Boolean = withTimeoutOrNull(3_000L) {
        while (!predicate()) delay(150L)
        true
    } ?: false

    private suspend fun awaitForeground(): Boolean = withContext(Dispatchers.Main.immediate) { awaitCondition(::inForeground) }

    private fun inForeground(): Boolean = activity.hasWindowFocus() && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        !activity.isFinishing && !activity.isDestroyed

    private fun activeReceipts(): List<AlarmReceipt> {
        val now = System.currentTimeMillis()
        val records = receipts.all.mapNotNull { (id, value) -> AlarmReceipt.fromJson(id, value as? String) }
        val expired = records.filter { it.triggerAt <= now }
        if (expired.isNotEmpty()) receipts.edit().apply { expired.forEach { remove(it.id) } }.apply()
        return records.filter { it.triggerAt > now }
    }

    private fun forget(receipt: AlarmReceipt) {
        receipts.edit().remove(receipt.id).apply()
    }
}

internal data class DeviceAlarmTime(val hour: Int, val minute: Int) {
    fun nextOccurrence(now: ZonedDateTime = ZonedDateTime.now()): ZonedDateTime {
        val local = now.toLocalDate().atTime(hour, minute)
        val today = local.atZone(now.zone)
        if (today.isAfter(now)) return today
        // A repeated local time may still have a second occurrence today.
        val later = today.withLaterOffsetAtOverlap()
        return if (later.isAfter(now)) later else local.plusDays(1).atZone(now.zone)
    }

    override fun toString() = "%02d:%02d".format(Locale.ROOT, hour, minute)
}

internal fun parseAlarmTime(arguments: JsonObject, additionalFields: Set<String> = emptySet()): DeviceAlarmTime {
    require(arguments.keys.all { it == "hour" || it == "minute" || it in additionalFields }) { "Unexpected alarm arguments." }
    fun read(name: String, range: IntRange): Int {
        val value = (arguments[name] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        return requireNotNull(value?.takeIf { it in range }) { "$name must be an integer from ${range.first} to ${range.last}." }
    }
    return DeviceAlarmTime(read("hour", 0..23), read("minute", 0..59))
}

private fun parseAlarmLabel(arguments: JsonObject): String? = arguments["label"]?.let {
    require(it is JsonPrimitive && it.isString && it.content.isNotBlank() &&
        it.content.length <= MAX_ALARM_LABEL_LENGTH && it.content.none(Char::isISOControl)) {
        "label must be a single line of 1 to $MAX_ALARM_LABEL_LENGTH characters."
    }
    it.content.trim()
}

private fun usesMiuiClock(target: ComponentName) = target.packageName == MIUI_CLOCK_PACKAGE &&
    target.className == "$MIUI_CLOCK_PACKAGE.HandleSetAlarmActivity"

internal fun miuiAlarmSwitch(nodes: List<DeviceScreenNode>, label: String): DeviceScreenNode? {
    val row = miuiAlarmRow(nodes, label) ?: return null
    return row.singleOrNull { it.viewId == "$MIUI_CLOCK_PACKAGE:id/clock_onoff" && it.checked != null }
}

internal fun miuiAlarmState(
    nodes: List<DeviceScreenNode>, label: String, time: DeviceAlarmTime, format24Hour: Boolean, amPm: String,
): Boolean? = miuiAlarmSwitch(nodes, label)?.checked?.takeIf { miuiAlarmTimeMatches(nodes, label, time, format24Hour, amPm) }

internal fun miuiAlarmTimeMatches(
    nodes: List<DeviceScreenNode>, label: String, time: DeviceAlarmTime, format24Hour: Boolean, amPm: String,
): Boolean {
    val row = miuiAlarmRow(nodes, label) ?: return false
    val display = row.singleOrNull { it.viewId == "$MIUI_CLOCK_PACKAGE:id/time_display" }?.text ?: return false
    val parts = display.trim().split(':')
    val expectedHour = if (format24Hour) time.hour else (time.hour + 11) % 12 + 1
    if (parts.size != 2 || parts[0].toIntOrNull() != expectedHour || parts[1].toIntOrNull() != time.minute) return false
    return format24Hour || row.singleOrNull { it.viewId == "$MIUI_CLOCK_PACKAGE:id/am_pm" }?.text?.trim()
        ?.equals(amPm.trim(), ignoreCase = true) == true
}

private fun miuiAlarmRow(nodes: List<DeviceScreenNode>, label: String): List<DeviceScreenNode>? {
    val labelNode = nodes.singleOrNull { it.viewId == "$MIUI_CLOCK_PACKAGE:id/label" && it.text == label } ?: return null
    val parent = labelNode.path.substringBeforeLast('.', missingDelimiterValue = "")
    if (parent.isEmpty()) return null
    return nodes.filter { it.path.substringBeforeLast('.', missingDelimiterValue = "") == parent }
}

private data class NextAlarm(val triggerAt: Long, val packageName: String?)

private data class AlarmReceipt(val id: String, val time: DeviceAlarmTime, val label: String?, val clockPackage: String, val triggerAt: Long) {
    val clockLabel: String get() = if (label == null) "AAH-$id" else "AAH-$id $label"

    fun result(status: String, message: String, verification: String? = null): String = buildJsonObject {
        put("status", status)
        put("verified", verification != null)
        put("alarm_id", id)
        put("time", time.toString())
        put("clock_label", clockLabel)
        verification?.let { put("verification", it) }
        put("message", message)
    }.toString()

    fun toJson(): JsonObject = buildJsonObject {
        put("hour", time.hour)
        put("minute", time.minute)
        label?.let { put("label", it) }
        put("package", clockPackage)
        put("trigger", triggerAt)
    }

    companion object {
        fun fromJson(id: String, stored: String?): AlarmReceipt? {
            if (!ALARM_ID.matches(id) || stored == null) return null
            return runCatching {
                val data = Json.parseToJsonElement(stored) as JsonObject
                AlarmReceipt(
                    id, parseAlarmTime(data, setOf("label", "package", "trigger")), parseAlarmLabel(data),
                    (data.getValue("package") as JsonPrimitive).content,
                    (data.getValue("trigger") as JsonPrimitive).content.toLong(),
                )
            }.getOrNull()
        }
    }
}

private fun integerSchema(maximum: Int) = buildJsonObject {
    put("type", "integer")
    put("minimum", 0)
    put("maximum", maximum)
}

private val hourSchema = integerSchema(23)
private val minuteSchema = integerSchema(59)
private val ALARM_ID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
private const val MAX_ALARM_LABEL_LENGTH = 60
private const val MIUI_CLOCK_PACKAGE = "com.android.deskclock"
