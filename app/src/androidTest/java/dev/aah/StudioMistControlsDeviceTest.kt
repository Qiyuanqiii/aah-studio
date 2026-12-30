package dev.aah

import dev.aah.lab.R
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

/** Uses the real settings and slider semantics; confined to an opt-in isolated emulator. */
@RunWith(AndroidJUnit4::class)
class StudioMistControlsDeviceTest : StudioWallpaperUiFixture() {
    private val opacity get() = app.getString(R.string.studio_glass_opacity)
    private val depth get() = app.getString(R.string.studio_glass_depth)
    private val reset get() = app.getString(R.string.studio_glass_reset)
    private val setProgress = AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS
    private val themeLabels = arrayOf("主题", "Appearance")
    private val dismissLabels = arrayOf("关闭", "关闭设置", "Close settings", "Close")

    private fun openThemes() {
        if (current().any { it.matches(app.getString(R.string.studio_open_navigation)) }) click(app.getString(R.string.studio_open_navigation))
        click(app.getString(R.string.studio_settings_title))
        // waitForIdle() can return while accessibility still exposes the outgoing
        // destination window. Wait for evidence of the settings dialog itself.
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            val nodes = current()
            val onThemePage = nodes.any { node ->
                (node.isHeading && themeLabels.any { node.matches(it) }) ||
                    (node.matches(app.getString(R.string.studio_settings_theme_native)) && node.radioControl() != null)
            }
            if (onThemePage || nodes.any { node -> dismissLabels.any { node.matches(it) } }) {
                if (!onThemePage) clickSettingsControl(*themeLabels, allowScroll = true)
                scrollTo(app.getString(R.string.studio_settings_theme_native))
                find(app.getString(R.string.studio_settings_theme_native)) { it.radioControl() != null }
                return
            }
            SystemClock.sleep(80)
        }
        error("Settings window did not open: ${visibleNavigation()}")
    }

    // Match the existing theme entry and grouped-settings entry without
    // a compile-time dependency on the other candidate's resources.
    private fun clickSettingsControl(vararg labels: String, allowScroll: Boolean = false) {
        fun clickIfVisible(): Boolean {
            val control = current().lastOrNull { node ->
                labels.any { node.matches(it) } && node.control()?.let { it.isClickable && it.isEnabled } == true
            }?.control() ?: return false
            assertTrue(control.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            ui.waitForIdle(300, 5_000)
            return true
        }
        ui.waitForIdle(300, 5_000)
        if (clickIfVisible()) return
        if (allowScroll) {
            for (direction in listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN,
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP)) {
                for (page in 0 until 8) {
                    val scroller = current().firstOrNull { it.isScrollable && direction in it.actionList } ?: break
                    if (!scroller.performAction(direction.id)) break
                    ui.waitForIdle(300, 5_000)
                    if (clickIfVisible()) return
                }
            }
        }
        error("Missing clickable settings control: ${labels.joinToString()}; visible: ${visibleNavigation()}")
    }

    private fun visibleNavigation() = current()
        .filter { it.isHeading || it.isClickable || it.isCheckable }
        .mapNotNull { it.text?.toString() ?: it.contentDescription?.toString() }
        .distinct().take(20).joinToString()

    private fun closeThemes() {
        clickSettingsControl(*dismissLabels)
        find(app.getString(R.string.studio_home_task_input))
    }

    private fun AccessibilityNodeInfo.isAdjustableSlider() =
        isEnabled && className == "android.widget.SeekBar" &&
            rangeInfo != null && actionList.any { it.id == setProgress.id }

    private fun slider(label: String): AccessibilityNodeInfo = try {
        expandWallpaperSettings()
        themeItem(label)
        val node = find(label) { it.isAdjustableSlider() }
        assertEquals("The label and seek action must be on the same node", label, node.text?.toString())
        assertEquals("One adjustable node per label", 1, current().count { it.matches(label) && it.isAdjustableSlider() })
        node
    } catch (failure: IllegalStateException) {
        val candidates = current().filter { it.matches(label) || it.className == "android.widget.SeekBar" }
        throw AssertionError("Missing adjustable $label. Visible candidates: " +
            candidates.joinToString { node ->
                "${node.className}[${node.text}/${node.contentDescription}; " +
                    "state=${node.stateDescription}; range=${node.rangeInfo?.current}; " +
                    "actions=${node.actionList.map { it.id }}]"
            }, failure)
    }

    private fun value(label: String, expected: Int) {
        val node = slider(label)
        assertEquals(0f, node.rangeInfo.min, 0f)
        assertEquals(100f, node.rangeInfo.max, 0f)
        assertEquals(expected.toFloat(), node.rangeInfo.current, 0f)
        assertEquals("$expected%", node.stateDescription?.toString())
    }

    private fun adjust(label: String, to: Int) {
        val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, to.toFloat()) }
        assertTrue("Could not adjust $label", slider(label).performAction(setProgress.id, args))
        find(label) { it.isAdjustableSlider() && it.rangeInfo.current == to.toFloat() && it.stateDescription?.toString() == "$to%" }
    }

    private fun withThemePreferences(test: (SharedPreferences) -> Unit) {
        assumeTrue(args.getString("studioUi") == "true")
        val preferences = app.getSharedPreferences("studio-theme", Context.MODE_PRIVATE)
        val keys = listOf("mode", "mist-glass-opacity", "mist-depth")
        val original = preferences.all.filterKeys { it in keys }
        check(original.all { (key, value) -> if (key == "mode") value is String else value is Int }) {
            "Theme fixture contains unexpected preference types; refusing to overwrite them"
        }
        try {
            test(preferences)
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

    @Test fun controlsAreIndependentPersistedAndResettable() = withThemePreferences { preferences ->
        assertTrue(preferences.edit().putString("mode", "native")
            .remove("mist-glass-opacity").remove("mist-depth").commit())
        withStudio {
            openThemes()
            assertTrue(current().none { it.matches(opacity) || it.matches(depth) })
            selectRadio(app.getString(R.string.studio_settings_theme_mist))
            value(opacity, 20)
            value(depth, 11)
            adjust(opacity, 0)
            value(depth, 11)
            assertEquals(0, preferences.getInt("mist-glass-opacity", -1))
            adjust(depth, 80)
            value(opacity, 0)
            assertEquals(80, preferences.getInt("mist-depth", -1))
            capture("mist-controls-clear")
            selectRadio(app.getString(R.string.studio_settings_theme_dark))
            assertTrue(current().none { it.matches(opacity) || it.matches(depth) })
            selectRadio(app.getString(R.string.studio_settings_theme_mist))
            value(opacity, 0)
            value(depth, 80)
            adjust(opacity, 100)
            value(depth, 80)
            capture("mist-controls-opaque")
        }
        withStudio {
            openThemes()
            assertTrue(radio(app.getString(R.string.studio_settings_theme_mist)).chosen())
            value(opacity, 100)
            value(depth, 80)
            scrollTo(reset)
            click(reset)
            value(opacity, 20)
            value(depth, 11)
            assertEquals(20, preferences.getInt("mist-glass-opacity", -1))
            assertEquals(11, preferences.getInt("mist-depth", -1))
            closeThemes()
        }
    }

    private fun windowBackgroundPixels(): List<Int> {
        ui.waitForIdle(500, 5_000)
        val image = requireNotNull(ui.takeScreenshot())
        val readable = if (image.config == Bitmap.Config.HARDWARE) {
            try {
                requireNotNull(image.copy(Bitmap.Config.ARGB_8888, false))
            } finally { image.recycle() }
        } else image
        return try {
            // The right gutter sits outside the workspace and destination text/card bounds.
            // Identical physical positions must show the same continuous window material.
            val x = readable.width - (7 * app.resources.displayMetrics.density).roundToInt()
            listOf(.22, .32, .42, .52, .62, .72, .77).map { y ->
                readable.getPixel(x, (readable.height * y).roundToInt())
            }
        } finally { readable.recycle() }
    }

    private fun difference(a: Int, b: Int) = maxOf(
        abs(Color.red(a) - Color.red(b)),
        abs(Color.green(a) - Color.green(b)),
        abs(Color.blue(a) - Color.blue(b)),
    )

    @Test fun destinationsShareTheRealWindowBackdrop() = withThemePreferences { preferences ->
        assertTrue(preferences.edit().putString("mode", "glass").putInt("mist-glass-opacity", 20).commit())
        withStudio {
            fun navigate(label: String) {
                if (current().any { it.matches(app.getString(R.string.studio_open_navigation)) }) click(app.getString(R.string.studio_open_navigation))
                click(label)
                find(label) { it.isHeading }
            }
            openThemes()
            adjust(opacity, 0)
            closeThemes()
            val clear = windowBackgroundPixels()
            assertTrue("Window should display the local gradient at 0% opacity",
                clear.any { difference(it, clear.first()) > 3 })
            capture("mist-workspace-clear")
            for (page in listOf(app.getString(R.string.studio_home_tasks), app.getString(R.string.studio_home_library))) {
                navigate(page)
                val changes = clear.zip(windowBackgroundPixels(), ::difference)
                assertTrue("$page must share window pixels with the conversation: $changes", changes.all { it <= 2 })
                capture(if (page == app.getString(R.string.studio_home_tasks)) "mist-tasks-continuity" else "mist-library-continuity")
                back()
                find(app.getString(R.string.studio_home_task_input))
            }
            openThemes()
            adjust(opacity, 100)
            closeThemes()
            val opaque = windowBackgroundPixels()
            assertTrue("100% must paint a solid #303438 window layer: ${opaque.map { Integer.toHexString(it) }}",
                opaque.all { difference(it, 0xFF303438.toInt()) <= 2 })
            capture("mist-workspace-opaque")
        }
    }
}
