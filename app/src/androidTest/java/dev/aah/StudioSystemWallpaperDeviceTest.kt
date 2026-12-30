package dev.aah

import dev.aah.lab.R
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/** Run only in the isolated guest after its separate QA fixture sets a synthetic wallpaper. */
@RunWith(AndroidJUnit4::class)
class StudioSystemWallpaperDeviceTest : StudioWallpaperUiFixture() {
    private val chinese get() = app.resources.configuration.locales[0]?.language == "zh"
    private val wallpaperLabel get() = app.getString(R.string.studio_system_wallpaper)
    private val opacityLabel get() = app.getString(R.string.studio_glass_opacity)

    private fun settingsAction(vararg labels: String, scroll: Boolean = false) {
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            val nodes = current()
            val node = nodes.lastOrNull { node ->
                labels.any { node.matches(it) } && node.control()?.let { it.isClickable && it.isEnabled } == true
            }?.control()
            if (node != null) {
                assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                ui.waitForIdle(300, 5_000)
                return
            }
            val next = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
            if (scroll) nodes.firstOrNull { it.isScrollable && next in it.actionList }?.performAction(next.id)
            SystemClock.sleep(100)
        }
        error("Missing settings control: ${labels.joinToString()}")
    }

    private fun openThemes() {
        if (current().any { it.matches(app.getString(R.string.studio_open_navigation)) }) click(app.getString(R.string.studio_open_navigation))
        click(app.getString(R.string.studio_settings_title))
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            val nodes = current()
            val onThemePage = nodes.any { it.isHeading && (it.matches("主题") || it.matches("Appearance")) }
            val hasDialog = nodes.any { it.matches("关闭") || it.matches("关闭设置") || it.matches("Close settings") || it.matches("Close") }
            if (onThemePage || hasDialog) {
                if (!onThemePage) settingsAction("主题", "Appearance", scroll = true)
                scrollTo(app.getString(R.string.studio_settings_theme_native))
                find(app.getString(R.string.studio_settings_theme_native)) { it.radioControl() != null }
                return
            }
            SystemClock.sleep(100)
        }
        error("Settings dialog not visible")
    }

    private fun closeThemes() {
        settingsAction("关闭", "关闭设置", "Close settings", "Close")
        find(app.getString(R.string.studio_home_task_input))
    }

    private fun toggle(expected: Boolean) {
        scrollTo(wallpaperLabel)
        val node = find(wallpaperLabel) { it.isCheckable && it.isClickable && it.isEnabled }
        assertEquals(!expected, node.chosen())
        assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        find(wallpaperLabel) { it.isCheckable && it.chosen() == expected }
    }

    private fun opacity(value: Int) = adjustSlider(opacityLabel, value)

    private fun adjustSlider(label: String, value: Int) {
        expandWallpaperSettings()
        themeItem(label)
        val action = AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS
        val node = find(label) { it.rangeInfo != null && it.actionList.any { action.id == it.id } }
        val values = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value.toFloat()) }
        assertTrue(node.performAction(action.id, values))
        find(label) { it.rangeInfo?.current == value.toFloat() }
    }

    private data class WindowState(
        val flags: Int,
        val touchToWallpaper: Boolean,
        val softInputMode: Int,
        val format: Int,
        val opaqueBackground: Boolean,
    ) {
        val hasWallpaper get() = flags and LayoutParams.FLAG_SHOW_WALLPAPER != 0
        val unrelatedFlags get() = flags and LayoutParams.FLAG_SHOW_WALLPAPER.inv()
    }

    private fun MainActivity.windowState(): WindowState {
        lateinit var state: WindowState
        instrumentation.runOnMainSync {
            val attributes = window.attributes
            @Suppress("DEPRECATION")
            val opaque = window.decorView.background?.opacity == PixelFormat.OPAQUE
            state = WindowState(attributes.flags, attributes.areWallpaperTouchEventsEnabled(), attributes.softInputMode,
                attributes.format, opaque)
        }
        return state
    }

    private fun MainActivity.waitForWallpaper(active: Boolean): WindowState {
        val deadline = SystemClock.uptimeMillis() + 12_000
        var last = windowState()
        while (SystemClock.uptimeMillis() < deadline) {
            last = windowState()
            if (last.hasWallpaper == active && (!active || !last.touchToWallpaper)) return last
            SystemClock.sleep(80)
        }
        var host = ""
        instrumentation.runOnMainSync {
            host = "taskRoot=$isTaskRoot, focus=${hasWindowFocus()}, multiWindow=$isInMultiWindowMode, " +
                "format=${window.attributes.format}, type=${window.attributes.type}, " +
                "metrics=${windowManager.currentWindowMetrics.bounds}/${windowManager.maximumWindowMetrics.bounds}"
        }
        error("Expected wallpaper=$active in main window with touch dispatch blocked; actual $last; $host")
    }

    private fun workspacePixels(): List<Int> {
        ui.waitForIdle(500, 5_000)
        val shot = requireNotNull(ui.takeScreenshot())
        val readable = if (shot.config == Bitmap.Config.HARDWARE) {
            try {
                requireNotNull(shot.copy(Bitmap.Config.ARGB_8888, false))
            } finally { shot.recycle() }
        } else shot
        return try {
            val x = readable.width - (7 * app.resources.displayMetrics.density).roundToInt()
            listOf(.22, .32, .42, .52, .62, .72, .77).map { y ->
                readable.getPixel(x, (readable.height * y).roundToInt())
            }
        } finally { readable.recycle() }
    }

    private fun difference(a: Int, b: Int) = maxOf(
        abs(Color.red(a) - Color.red(b)), abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)),
    )

    private fun luminance(color: Int): Double {
        fun channel(code: Int): Double {
            val value = code / 255.0
            return if (value <= .04045) value / 12.92 else ((value + .055) / 1.055).pow(2.4)
        }
        return .2126 * channel(Color.red(color)) + .7152 * channel(Color.green(color)) + .0722 * channel(Color.blue(color))
    }

    @Test fun realToggleLimitsWallpaperToTheForegroundMistWorkspace() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioWallpaperSynthetic") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        val preferences = app.getSharedPreferences("studio-theme", Context.MODE_PRIVATE)
        val otherThemes = mapOf(app.getString(R.string.studio_settings_theme_native) to "native", app.getString(R.string.studio_settings_theme_light) to "light", app.getString(R.string.studio_settings_theme_dark) to "dark", app.getString(R.string.studio_settings_theme_sketchbook) to "sketchbook")
        val switches = (otherThemes.values + "mist").map { "$it-system-wallpaper" }
        val keys = setOf("mode", "mist-glass-opacity") + switches + switches.map { "$it-brightness" }
        val old = preferences.all.filterKeys { it in keys }
        check(old.all { (key, value) ->
            when (key) {
                "mode" -> value is String
                in switches -> value is Boolean
                else -> value is Int
            }
        })
        try {
            val setup = preferences.edit().putString("mode", "glass").putInt("mist-glass-opacity", 0)
            switches.forEach { setup.remove(it).remove("$it-brightness") }
            assertTrue(setup.commit())
            withStudio {
                lateinit var host: MainActivity
                instrumentation.runOnMainSync {
                    host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().single()
                }
                val original = host.waitForWallpaper(active = false)
                assertEquals("Alpha buffer is prepared before attach", PixelFormat.RGBA_8888, original.format)
                assertTrue("Default-off must still have an opaque background", original.opaqueBackground)
                val local = workspacePixels()
                capture("wallpaper-fixture-local")
                openThemes()
                toggle(expected = true)
                assertFalse(host.waitForWallpaper(active = false).hasWallpaper)
                closeThemes()
                val active = host.waitForWallpaper(active = true)
                assertEquals(original.unrelatedFlags, active.unrelatedFlags)
                assertEquals(original.softInputMode, active.softInputMode)
                assertEquals(original.format, active.format)
                assertFalse("The actual app decor must have an alpha scrim", active.opaqueBackground)
                // withStudio starts by component. Opening the launcher icon afterwards must
                // reuse that root Activity, otherwise the second window cannot show wallpaper.
                instrumentation.runOnMainSync {
                    host.startActivity(Intent.makeMainActivity(host.componentName)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
                }
                instrumentation.waitForIdleSync()
                ui.waitForIdle(500, 5_000)
                instrumentation.runOnMainSync {
                    val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    assertTrue("Launcher must reuse the Studio root window", host in resumed && host.isTaskRoot)
                }
                host.waitForWallpaper(active = true)
                val visible = workspacePixels()
                capture("wallpaper-fixture-active")
                assertTrue("Synthetic wallpaper must change actual workspace pixels: ${visible.map { Integer.toHexString(it) }}",
                    local.zip(visible, ::difference).any { it >= 4 })
                val ink = luminance(0xFFE8E9ED.toInt())
                assertTrue("Sampled wallpaper background must keep the caption color readable",
                    visible.all { (ink + .05) / (luminance(it) + .05) >= 4.5 })

                // Mutate only the owned sandbox Activity's secure bit. No screenshot
                // or wallpaper state inspection is performed while the bit is set.
                assertFalse(active.flags and LayoutParams.FLAG_SECURE != 0)
                instrumentation.runOnMainSync { host.window.addFlags(LayoutParams.FLAG_SECURE) }
                try {
                    val secureFallback = host.waitForWallpaper(active = false)
                    assertTrue(secureFallback.flags and LayoutParams.FLAG_SECURE != 0)
                    assertEquals(original.touchToWallpaper, secureFallback.touchToWallpaper)
                    assertEquals(original.format, secureFallback.format)
                    assertTrue("The secure window must already have an opaque drawable", secureFallback.opaqueBackground)
                } finally {
                    instrumentation.runOnMainSync { host.window.clearFlags(LayoutParams.FLAG_SECURE) }
                }
                host.waitForWallpaper(active = true)

                // Visit the actual Android directory chooser and cancel without
                // granting access or capturing any of the system picker's contents.
                click(app.getString(R.string.studio_home_open_project))
                val pickerDeadline = SystemClock.uptimeMillis() + 12_000
                while (SystemClock.uptimeMillis() < pickerDeadline &&
                    ui.rootInActiveWindow?.packageName?.toString()?.contains("documentsui", ignoreCase = true) != true) {
                    SystemClock.sleep(80)
                }
                assertTrue("The Android document picker must actually open",
                    ui.rootInActiveWindow?.packageName?.toString()?.contains("documentsui", ignoreCase = true) == true)
                val pickerFallback = host.waitForWallpaper(active = false)
                assertEquals(original.format, pickerFallback.format)
                assertTrue("The file chooser must leave an opaque app drawable", pickerFallback.opaqueBackground)
                assertEquals(original.touchToWallpaper, pickerFallback.touchToWallpaper)
                back()
                find(app.getString(R.string.studio_home_task_input))
                host.waitForWallpaper(active = true)

                openThemes()
                val dialogFallback = host.waitForWallpaper(active = false)
                assertEquals(original.touchToWallpaper, dialogFallback.touchToWallpaper)
                capture("wallpaper-fixture-settings-private")
                opacity(100)
                closeThemes()
                host.waitForWallpaper(active = false)
                assertTrue(workspacePixels().all { difference(it, 0xFF303438.toInt()) <= 2 })
                capture("wallpaper-fixture-solid")

                openThemes()
                opacity(0)
                val brightness = if (chinese) "系统壁纸亮度" else "System wallpaper brightness"
                for ((label, key) in otherThemes) {
                    selectRadio(label)
                    toggle(expected = true)
                    adjustSlider(brightness, 55)
                    closeThemes()
                    host.waitForWallpaper(active = true)
                    assertEquals(55, preferences.getInt("$key-system-wallpaper-brightness", -1))
                    openThemes()
                    toggle(expected = false)
                    closeThemes()
                    host.waitForWallpaper(active = false)
                    openThemes()
                }
                selectRadio(app.getString(R.string.studio_settings_theme_mist))
                toggle(expected = false)
                closeThemes()
                val restored = host.waitForWallpaper(active = false)
                assertEquals(original, restored)
                assertTrue(local.zip(workspacePixels(), ::difference).all { it <= 2 })
                assertFalse(preferences.getBoolean("mist-system-wallpaper", true))
            }
        } finally {
            val edit = preferences.edit()
            for (key in keys) {
                when (val value = old[key]) {
                    is String -> edit.putString(key, value)
                    is Int -> edit.putInt(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                    else -> edit.remove(key)
                }
            }
            assertTrue(edit.commit())
        }
    }
}
