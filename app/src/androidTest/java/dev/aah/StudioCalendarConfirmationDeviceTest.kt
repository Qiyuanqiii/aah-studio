package dev.aah

import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.provider.CalendarContract
import dev.aah.lab.R
import dev.aah.lab.ToolApprovalDenied
import java.util.Locale
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class StudioCalendarConfirmationDeviceTest : StudioUiFixture() {
    @Test fun absolutePreviewCanBeDeclinedWithoutTouchingTheProvider() = withStudio {
        val fields = buildJsonObject {
            put("title", "Synthetic study"); put("date", "tomorrow"); put("time", "09:00"); put("duration_minutes", 30)
        }
        val permissions = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        val before = permissions.map(app::checkSelfPermission)
        runBlocking {
            val answer = async(Dispatchers.Main) {
                runCatching { suspendCoroutineUninterceptedOrReturn<String?> { StudioCalendarConfirmationFixture.request(app, fields, it) } }
            }
            val title = R.string.studio_calendar_create_title
            val locale = listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE).map {
                app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(it) })
            }
            // Compose may be using an explicit in-app locale independently of the Activity.
            val labels = locale.map { it.getString(title) }
            assertNotEquals(labels[0], labels[1])
            find("Synthetic study")
            val shown = locale.single { context -> current().any { it.matches(context.getString(title)) } }
            find("2026-12-31 09:00 +08:00 → 2026-12-31 09:30 +08:00 · Asia/Shanghai")
            find(shown.getString(R.string.studio_calendar_create_scope))
            find(shown.getString(R.string.studio_calendar_allow_once))
            capture("calendar-confirmation")
            click(shown.getString(R.string.studio_calendar_decline))
            assertTrue(answer.await().exceptionOrNull() is ToolApprovalDenied)
        }
        assertEquals(before, permissions.map(app::checkSelfPermission))
        val intent = StudioCalendarConfirmationFixture.viewIntent(420001)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("${CalendarContract.Events.CONTENT_URI}/420001", intent.dataString)
        assertNull(intent.extras)
        assertEquals(0, intent.flags)
    }
}
