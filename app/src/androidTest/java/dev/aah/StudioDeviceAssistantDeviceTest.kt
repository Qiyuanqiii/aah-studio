package dev.aah

import android.Manifest
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.aah.lab.R
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Disposable emulator only: use the real settings, registry and ordered schemas, not a model or a tool action. */
@RunWith(AndroidJUnit4::class)
class StudioDeviceAssistantDeviceTest : StudioUiFixture() {
    private fun openAssistant(): String {
        if (current().any { it.matches(app.getString(R.string.studio_open_navigation)) }) click(app.getString(R.string.studio_open_navigation))
        click(app.getString(R.string.studio_settings_title))
        find(app.getString(R.string.studio_settings_title))
        val title = app.getString(R.string.studio_device_assistant_title)
        scrollTo(title)
        click(title)
        return app.getString(R.string.studio_device_assistant_toggle).also { scrollTo(it) }
    }

    private fun schemas(mode: Boolean): List<Triple<String, String, String>> {
        lateinit var host: MainActivity
        instrumentation.runOnMainSync {
            host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().single()
        }
        return StudioDeviceCatalogFixture.tools(host, mode).map { Triple(it.name, it.description, it.inputSchema.toString()) }
    }

    @Test fun newTaskPreferenceChangesOnlyPersonalDeviceSchemas() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioUiEmpty") == "true")
        val prefs = app.getSharedPreferences("studio-device-assistant", Context.MODE_PRIVATE)
        val key = "enabled-for-new-model-tasks"
        val before = prefs.all[key]
        require(before == null || before is Boolean)
        val permissions = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        val grants = permissions.map(app::checkSelfPermission)
        val personal = listOf("set_alarm", "cancel_alarm", "create_calendar_event", "list_calendar_events", "cancel_calendar_event")
        lateinit var off: List<Triple<String, String, String>>
        lateinit var on: List<Triple<String, String, String>>
        try {
            assertTrue(prefs.edit().remove(key).commit())
            withStudio {
                val label = openAssistant()
                find(label) { it.radioControl()?.chosen() == false }
                val initialMode = StudioDeviceCatalogFixture.newTaskDeviceAssistant(app)
                assertFalse(initialMode)
                off = schemas(initialMode)
                assertEquals(listOf("device_status", "open_display_settings", "search_browser", "launch_app",
                    "read_current_screen", "click_screen"), off.map { it.first })
                capture("device-assistant-off")
                click(label)
                find(label) { it.radioControl()?.chosen() == true }
                val newMode = StudioDeviceCatalogFixture.newTaskDeviceAssistant(app)
                assertTrue(newMode)
                on = schemas(newMode)
                assertEquals(personal, on.map { it.first }.filter { it in personal })
                assertEquals(off, on.filterNot { it.first in personal })
                assertEquals(off.map { it.first }.take(2) + personal + off.map { it.first }.drop(2), on.map { it.first })
                assertEquals(off, schemas(initialMode))
                capture("device-assistant-on")
            }
            withStudio {
                val label = openAssistant()
                find(label) { it.radioControl()?.chosen() == true }
                assertEquals(on, schemas(StudioDeviceCatalogFixture.newTaskDeviceAssistant(app)))
                click(label)
                find(label) { it.radioControl()?.chosen() == false }
                assertEquals(off, schemas(StudioDeviceCatalogFixture.newTaskDeviceAssistant(app)))
                assertEquals(on, schemas(true))
            }
            assertEquals(grants, permissions.map(app::checkSelfPermission))
        } finally {
            val editor = prefs.edit()
            if (before is Boolean) editor.putBoolean(key, before) else editor.remove(key)
            assertTrue(editor.commit())
        }
    }
}
