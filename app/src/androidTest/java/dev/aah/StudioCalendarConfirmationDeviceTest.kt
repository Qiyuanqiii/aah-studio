package dev.aah

import android.app.LocaleManager
import android.Manifest
import android.content.Context
import android.os.Build
import android.os.LocaleList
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
import org.junit.Assume.assumeTrue
import org.junit.Test

class StudioCalendarConfirmationDeviceTest : StudioUiFixture() {
    @Test fun absolutePreviewCanBeDeclinedWithoutTouchingTheProvider() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioUiEmpty") == "true" && Build.VERSION.SDK_INT >= 33)
        val fields = buildJsonObject {
            put("title", "Task-42"); put("location", "desk-review"); put("date", "tomorrow")
            put("time", "09:00"); put("duration_minutes", 30)
        }
        val permissions = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        val before = permissions.map(app::checkSelfPermission)
        val locales = app.getSystemService(LocaleManager::class.java)
        val formerLocales = locales.applicationLocales
        val formerSystem = locales.systemLocales.toLanguageTags()
        // Keep the OS-provided Activity language opposite AAH’s private presentation language.
        val prefs = app.getSharedPreferences("studio-ui-language", Context.MODE_PRIVATE)
        val formerChoice = prefs.getString("choice", null)
        try {
            for ((tag, shot) in listOf("en" to "en", "zh-Hans" to "zh")) {
                assertTrue(prefs.edit().putString("choice", tag).commit())
                val hostTag = if (tag == "en") "zh-CN" else "en-US"
                val hostLocales = LocaleList.forLanguageTags(hostTag)
                locales.applicationLocales = hostLocales
                val expected = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
                    setLocale(Locale.forLanguageTag(tag))
                })
                val other = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
                    setLocale(Locale.forLanguageTag(hostTag))
                })
                instrumentation.setInTouchMode(true)
                val activity = instrumentation.startActivitySync(
                    Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                try {
                    instrumentation.waitForIdleSync()
                    val labels = listOf(R.string.studio_calendar_create_title, R.string.studio_calendar_create_scope,
                        R.string.studio_calendar_allow_once, R.string.studio_calendar_decline)
                    fun assertHostUnchanged() {
                        assertEquals(hostLocales.toLanguageTags(), locales.applicationLocales.toLanguageTags())
                        assertEquals(formerSystem, locales.systemLocales.toLanguageTags())
                        for (label in labels) {
                            assertNotEquals(expected.getString(label), other.getString(label))
                            assertEquals(other.getString(label), activity.getString(label))
                        }
                    }
                    assertHostUnchanged()
                    runBlocking {
                        val answer = async(Dispatchers.Main) {
                            runCatching { suspendCoroutineUninterceptedOrReturn<String?> { StudioCalendarConfirmationFixture.request(app, fields, it) } }
                        }
                        for (label in labels) find(expected.getString(label))
                        val nodes = current()
                        for (label in labels) assertFalse(nodes.any { it.matches(other.getString(label)) })
                        find("Task-42")
                        find("desk-review")
                        find("2026-12-31 09:00 +08:00 → 2026-12-31 09:30 +08:00 · Asia/Shanghai")
                        capture("calendar-confirmation-$shot")
                        click(expected.getString(R.string.studio_calendar_decline))
                        assertTrue(answer.await().exceptionOrNull() is ToolApprovalDenied)
                    }
                    assertHostUnchanged()
                    // Actual task details from reopened offline checkpoints, with opposite host locales.
                    StudioCalendarConfirmationFixture.showTaskDetails(app, fields).use {
                        click(expected.getString(R.string.studio_home_tasks))
                        click(StudioCalendarConfirmationFixture.REJECTED)
                        val sensitive = R.string.studio_calendar_sensitive_text
                        scrollTo(expected.getString(sensitive))
                        assertFalse(current().any { it.matches(other.getString(sensitive)) })
                        capture("calendar-status-rejected-$shot")
                        if (activity.resources.configuration.screenWidthDp < 600) click("返回")
                        click("等我处理")
                        click(StudioCalendarConfirmationFixture.WAITING)
                        val waiting = R.string.studio_calendar_waiting_status
                        scrollTo(expected.getString(waiting))
                        assertFalse(current().any { it.matches(other.getString(waiting)) })
                        scrollTo(expected.getString(R.string.studio_calendar_create_title))
                        assertFalse(current().any { it.matches(other.getString(R.string.studio_calendar_create_title)) })
                        capture("calendar-status-waiting-$shot")
                    }
                    assertHostUnchanged()
                } finally {
                    instrumentation.runOnMainSync { activity.finish() }
                    instrumentation.waitForIdleSync()
                }
                assertEquals(before, permissions.map(app::checkSelfPermission))
            }
        } finally {
            val editor = prefs.edit()
            if (formerChoice == null) editor.remove("choice") else editor.putString("choice", formerChoice)
            assertTrue(editor.commit())
            locales.applicationLocales = formerLocales
            instrumentation.waitForIdleSync()
        }
        StudioCalendarConfirmationFixture.verifyAgendaSelection()
        val intent = StudioCalendarConfirmationFixture.viewIntent(420001)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("${CalendarContract.Events.CONTENT_URI}/420001", intent.dataString)
        assertNull(intent.extras)
        assertEquals(0, intent.flags)
    }
}
