package dev.aah

import android.content.Context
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
        scrollTo("主题")
        click("主题")
        find("返回")
    }

    private fun selected(label: String): Boolean {
        val node = scrollTo(label)
        val radio = generateSequence(node) { it.parent }.firstOrNull { it.isCheckable }
            ?: error("Missing radio semantics: $label")
        assertTrue("$label must be available", radio.isEnabled)
        return radio.chosen()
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
                    scrollTo(label)
                    click(label)
                    assertEquals(wire, preferences.getString("mode", null))
                    // The preference write can precede the updated Compose accessibility tree.
                    find(label) { it.control()?.chosen() == true }
                    for (candidate in choices.keys) assertEquals(candidate, candidate == label, selected(candidate))
                }
                click("返回")
                scrollTo("速写本")
                click("关闭")
                find("任务指令")
            }
            withStudio {
                openThemes()
                assertTrue(selected("速写本"))
                click("关闭")
            }
        } finally {
            assertTrue(preferences.edit().putString("mode", original).commit())
        }
    }
}
