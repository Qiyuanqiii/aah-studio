package dev.aah.lab

import java.time.ZonedDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceAlarmToolsTest {
    @Test fun noonUsesTheNextLocalOccurrenceAndRequiresNumericFields() {
        val noon = parseAlarmTime(Json.parseToJsonElement("""{"hour":12,"minute":0}""").jsonObject)
        assertEquals("12:00", noon.toString())
        val beforeNoon = ZonedDateTime.parse("2026-12-01T11:59:50+08:00[Asia/Hong_Kong]")
        assertEquals(beforeNoon.plusSeconds(10), noon.nextOccurrence(beforeNoon))
        assertEquals(beforeNoon.plusDays(1).plusSeconds(10), noon.nextOccurrence(beforeNoon.plusSeconds(10)))

        for (arguments in listOf("""{"hour":"12","minute":0}""", """{"hour":24,"minute":0}""",
            """{"hour":12}""", """{"hour":12,"minute":0,"repeat":true}""")) {
            assertThrows(IllegalArgumentException::class.java) { parseAlarmTime(Json.parseToJsonElement(arguments).jsonObject) }
        }
    }

    @Test fun nextAlarmUsesTheEarliestStrictlyFutureInstantInAnOverlap() {
        val alarm = parseAlarmTime(Json.parseToJsonElement("""{"hour":1,"minute":30}""").jsonObject)
        fun ny(time: String) = ZonedDateTime.parse("2026-11-${time}[America/New_York]")
        for ((now, expected) in listOf(
            "01T01:10-04:00" to "01T01:30-04:00",
            "01T01:30-04:00" to "01T01:30-05:00",
            "01T01:40-04:00" to "01T01:30-05:00",
            "01T01:10-05:00" to "01T01:30-05:00",
            "01T01:30-05:00" to "02T01:30-05:00",
        )) assertEquals("requested at $now", ny(expected), alarm.nextOccurrence(ny(now)))
    }

    @Test fun nextAlarmHandlesAHalfHourOverlapAndRetainsSpringGapPolicy() {
        val now = ZonedDateTime.parse("2026-04-05T01:50+11:00[Australia/Lord_Howe]")
        assertEquals(ZonedDateTime.parse("2026-04-05T01:45+10:30[Australia/Lord_Howe]"),
            DeviceAlarmTime(1, 45).nextOccurrence(now))

        val beforeGap = ZonedDateTime.parse("2026-03-08T01:55-05:00[America/New_York]")
        val shifted = ZonedDateTime.parse("2026-03-08T03:30-04:00[America/New_York]")
        assertEquals(shifted, DeviceAlarmTime(2, 30).nextOccurrence(beforeGap))
    }

    @Test fun miuiOnlySelectsTheSwitchInTheUniqueMatchingAlarmRow() {
        val other = row("0.0", "Existing alarm", checked = true)
        val target = row("0.1", "AAH-new", checked = false)
        val matched = miuiAlarmSwitch(other + target, "AAH-new")
        assertEquals("0.1.2", matched?.path)
        assertEquals(false, matched?.checked)
        assertNull(miuiAlarmSwitch(other + target.filter { it.checked == null }, "AAH-new"))
        assertNull(miuiAlarmSwitch(other + target + row("0.2", "AAH-new", checked = true), "AAH-new"))
        assertNull(miuiAlarmSwitch(other + target, "AAH"))
    }

    @Test fun miuiAlarmTimeDistinguishesNoonFromMidnightInTwelveHourFormat() {
        val nodes = row("0.0", "AAH-new", checked = true)
        assertTrue(miuiAlarmTimeMatches(nodes, "AAH-new", DeviceAlarmTime(12, 0), format24Hour = false, amPm = "PM"))
        assertTrue(miuiAlarmTimeMatches(nodes, "AAH-new", DeviceAlarmTime(12, 0), format24Hour = true, amPm = "PM"))
        assertFalse(miuiAlarmTimeMatches(nodes, "AAH-new", DeviceAlarmTime(0, 0), format24Hour = false, amPm = "AM"))
    }

    @Test fun miuiAlarmStateDistinguishesAnInactiveAlarmFromAnUnobservedAlarm() {
        val noon = DeviceAlarmTime(12, 0)
        val disabled = row("0.1", "AAH-new", checked = false)
        assertEquals(false, miuiAlarmState(disabled, "AAH-new", noon, format24Hour = true, amPm = "PM"))
        assertNull(miuiAlarmState(disabled, "AAH-new", DeviceAlarmTime(13, 0), format24Hour = true, amPm = "PM"))
        assertNull(miuiAlarmState(disabled, "AAH-other", noon, format24Hour = true, amPm = "PM"))
    }

    private fun row(path: String, label: String, checked: Boolean) = listOf(
        node("$path.0", "label", text = label),
        node("$path.1", "time_display", text = "12:00"),
        node("$path.2", "clock_onoff", checked = checked),
        node("$path.3", "am_pm", text = "PM"),
    )

    private fun node(path: String, id: String, text: String? = null, checked: Boolean? = null) = DeviceScreenNode(
        path = path, type = null, text = text, description = null, checked = checked,
        viewId = "com.android.deskclock:id/$id", clickable = checked != null, bounds = "[0,0][1,1]",
    )
}
