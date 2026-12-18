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
    private fun openSettings() {
        if (current().any { it.matches("打开导航") }) click("打开导航")
        click("设置")
        find(app.getString(R.string.studio_settings_application))
    }

    private fun openThemes() {
        openSettings()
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

    @Test fun settingsNavigationShowsCurrentThemeAndDescription() {
        assumeTrue(args.getString("studioUi") == "true")
        val preferences = app.getSharedPreferences("studio-theme", Context.MODE_PRIVATE)
        val original = preferences.getString("mode", null)
        val appearance = app.getString(R.string.studio_settings_theme)
        fun summary(theme: Int) = app.getString(
            R.string.studio_settings_theme_summary,
            app.getString(theme),
            app.getString(R.string.studio_settings_theme_description),
        )
        try {
            assertTrue(preferences.edit().putString("mode", "native").commit())
            withStudio {
                openSettings()
                scrollTo(summary(R.string.studio_settings_theme_native))
                scrollTo(appearance)
                tap(appearance)
                find(app.getString(R.string.studio_settings_back))
                val rail = current().any { it.matches(appearance) && it.control()?.chosen() == true }
                val width = app.resources.configuration.screenWidthDp
                if (width >= 800) assertTrue("The tablet rail must stay visible", rail)
                if (width < 600) assertTrue("A phone should show only the selected page", !rail)
                selectRadio("雾透")
                if (!rail) {
                    click(app.getString(R.string.studio_settings_back))
                }
                find(summary(R.string.studio_settings_theme_mist))
                assertTrue(current().none { it.matches(summary(R.string.studio_settings_theme_native)) })
                capture("settings-current-theme")
                click(app.getString(R.string.studio_settings_close))
            }
        } finally {
            assertTrue(preferences.edit().putString("mode", original).commit())
        }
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
