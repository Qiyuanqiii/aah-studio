package dev.aah

import android.content.Context
import dev.aah.lab.R
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in on an isolated emulator. Only the theme is changed, then restored. No model is needed. */
@RunWith(AndroidJUnit4::class)
class StudioThemeDeviceTest : StudioUiFixture() {
    private fun openThemes() {
        if (current().any { it.matches("打开导航") }) click("打开导航")
        click("设置")
        val appearance = app.getString(R.string.studio_settings_theme)
        scrollTo(appearance)
        click(appearance)
        find(app.getString(R.string.studio_settings_back))
    }

    private fun selected(label: String): Boolean {
        val control = radio(label)
        assertTrue("$label must be available", control.isEnabled)
        return control.chosen()
    }

    @Test fun switchingThemesIsImmediateExclusiveAndSurvivesRelaunch() {
        assumeTrue(args.getString("studioUi") == "true")
        val preferences = app.getSharedPreferences("studio-theme", Context.MODE_PRIVATE)
        val original = preferences.getString("mode", null)
        try {
            assertTrue(preferences.edit().remove("mode").commit())
            withStudio {
                openThemes()
                assertTrue(selected("原生"))
                val choices = linkedMapOf(
                    "浅色" to "light", "深色" to "dark", "雾透" to "glass",
                    "原生" to "native", "速写本" to "sketchbook",
                )
                for ((label, wire) in choices) {
                    selectRadio(label)
                    assertEquals(wire, preferences.getString("mode", null))
                    for (candidate in choices.keys) assertEquals(candidate, candidate == label, selected(candidate))
                }
                click(app.getString(R.string.studio_settings_back))
                scrollTo(app.getString(R.string.studio_settings_theme))
                click(app.getString(R.string.studio_settings_close))
                find("任务指令")
            }
            withStudio {
                openThemes()
                assertTrue(selected("速写本"))
                click(app.getString(R.string.studio_settings_close))
            }
        } finally {
            assertTrue(preferences.edit().putString("mode", original).commit())
        }
    }
}
