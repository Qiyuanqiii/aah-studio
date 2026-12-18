package dev.aah

import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Uses the real settings and slider semantics; confined to an opt-in isolated emulator. */
@RunWith(AndroidJUnit4::class)
class StudioMistControlsDeviceTest : StudioUiFixture() {
    private val chinese get() = app.resources.configuration.locales[0]?.language == "zh"
    private val opacity get() = if (chinese) "玻璃不透明度" else "Glass opacity"
    private val depth get() = if (chinese) "玻璃深度" else "Glass depth"
    private val reset get() = if (chinese) "恢复雾透默认值" else "Reset glass settings"
    private val setProgress = AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS

    private fun openThemes() {
        if (current().any { it.matches("打开导航") }) click("打开导航")
        click("设置")
        scrollTo("主题")
        click("主题")
        find("原生") { it.radioControl() != null }
    }

    private fun slider(label: String): AccessibilityNodeInfo {
        scrollTo(label)
        return find(label) { it.isEnabled && it.rangeInfo != null && setProgress in it.actionList }
    }

    private fun value(label: String, expected: Int) {
        assertEquals(expected.toFloat(), slider(label).rangeInfo.current, 0f)
    }

    private fun adjust(label: String, to: Int) {
        val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, to.toFloat()) }
        assertTrue("Could not adjust $label", slider(label).performAction(setProgress.id, args))
        find(label) { it.rangeInfo?.current == to.toFloat() }
    }

    @Test fun controlsAreIndependentPersistedAndResettable() {
        assumeTrue(args.getString("studioUi") == "true")
        val preferences = app.getSharedPreferences("studio-theme", Context.MODE_PRIVATE)
        val keys = listOf("mode", "mist-glass-opacity", "mist-depth")
        val original = preferences.all.filterKeys { it in keys }
        check(original.all { (key, value) -> if (key == "mode") value is String else value is Int }) {
            "Theme fixture contains unexpected preference types; refusing to overwrite them"
        }
        try {
            assertTrue(preferences.edit().putString("mode", "native")
                .remove("mist-glass-opacity").remove("mist-depth").commit())
            withStudio {
                openThemes()
                assertTrue(current().none { it.matches(opacity) || it.matches(depth) })
                selectRadio("雾透")
                value(opacity, 20)
                value(depth, 11)
                adjust(opacity, 0)
                value(depth, 11)
                assertEquals(0, preferences.getInt("mist-glass-opacity", -1))
                adjust(depth, 80)
                value(opacity, 0)
                assertEquals(80, preferences.getInt("mist-depth", -1))
                capture("mist-controls-clear")
                selectRadio("深色")
                assertTrue(current().none { it.matches(opacity) || it.matches(depth) })
                selectRadio("雾透")
                value(opacity, 0)
                value(depth, 80)
                adjust(opacity, 100)
                value(depth, 80)
                capture("mist-controls-opaque")
            }
            withStudio {
                openThemes()
                assertTrue(radio("雾透").chosen())
                value(opacity, 100)
                value(depth, 80)
                scrollTo(reset)
                click(reset)
                value(opacity, 20)
                value(depth, 11)
                assertEquals(20, preferences.getInt("mist-glass-opacity", -1))
                assertEquals(11, preferences.getInt("mist-depth", -1))
            }
        } finally {
            val edit = preferences.edit()
            for (key in keys) {
                when (val value = original[key]) {
                    is String -> edit.putString(key, value)
                    is Int -> edit.putInt(key, value)
                    else -> edit.remove(key)
                }
            }
            assertTrue(edit.commit())
        }
    }
}
