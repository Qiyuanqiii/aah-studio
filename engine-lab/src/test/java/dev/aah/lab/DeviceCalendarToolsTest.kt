package dev.aah.lab

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class DeviceCalendarToolsTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-01T18:00:00Z"), ZoneId.of("Asia/Hong_Kong"))

    @Test
    fun tomorrowUsesTheDeviceLocalDateAndDefaultsToOneHour() {
        val event = parse("""{"title":"午饭","date":"tomorrow","time":"12:00"}""")

        assertEquals("午饭", event.title)
        assertNull(event.location)
        assertEquals(Instant.parse("2026-12-03T04:00:00Z"), event.start)
        assertEquals(Instant.parse("2026-12-03T05:00:00Z"), event.end)
        assertEquals(ZoneId.of("Asia/Hong_Kong"), event.zone)
    }

    @Test
    fun explicitTimeZoneControlsTheDateAndKeepsTheSelectedRestaurant() {
        val event = parse("""{"title":"午饭","date":"tomorrow","time":"12:00","time_zone":"America/New_York",
            "duration_minutes":90,"location":"  Maple Café, 12 Spring Street  "}""")

        assertEquals("Maple Café, 12 Spring Street", event.location)
        assertEquals(Instant.parse("2026-12-02T17:00:00Z"), event.start)
        assertEquals(Instant.parse("2026-12-02T18:30:00Z"), event.end)
    }

    @Test
    fun rejectsDatesAndTimesThatCannotCreateTheRequestedEvent() {
        assertThrows(StudioExtensionToolException::class.java) {
            parse("""{"title":"午饭","date":"2026-02-29","time":"12:00"}""")
        }
        for ((date, time) in listOf("2026-03-08" to "02:30", "2026-11-01" to "01:30")) {
            assertThrows(IllegalArgumentException::class.java) {
                parse("""{"title":"午饭","date":"$date","time":"$time","time_zone":"America/New_York"}""")
            }
        }
    }

    private fun parse(arguments: String) = parseDeviceCalendarEvent(Json.parseToJsonElement(arguments).jsonObject, clock)
}
