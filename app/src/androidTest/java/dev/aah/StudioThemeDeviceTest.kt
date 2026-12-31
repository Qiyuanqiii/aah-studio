package dev.aah

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import dev.aah.lab.R
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Opt in on an isolated emulator. Only the theme is changed, then restored. No model is needed. */
@RunWith(AndroidJUnit4::class)
class StudioThemeDeviceTest : StudioWallpaperUiFixture() {
    @Test fun builtInLandscapeCanBeHiddenWithoutChangingWallpaperOrTheme() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioUiEmpty") == "true")
        val preferences = app.getSharedPreferences("studio-theme", Context.MODE_PRIVATE)
        val key = "studio-landscape"
        val mode = preferences.getString("mode", null)
        val original = preferences.all[key]
        val label = app.getString(R.string.wallpaper_landscape)
        check(original == null || original is Boolean)
        check(!preferences.getBoolean("native-system-wallpaper", false))
        check(!File(app.noBackupFilesDir, "studio-workspace.webp").exists())
        fun expectLandscape(enabled: Boolean) {
            themeItem(label)
            find(label) { it.radioControl()?.chosen() == enabled }
        }
        try {
            assertTrue(preferences.edit().putString("mode", "native").remove(key).commit())
            val before = preferences.all.toMap()
            withStudio {
                capture("landscape-default")
                openThemes()
                expectLandscape(true)
                click(label)
                expectLandscape(false)
                assertEquals(before + (key to false), preferences.all)
                click(app.getString(R.string.studio_settings_close))
                find(app.getString(R.string.studio_home_task_input))
                capture("landscape-hidden")
            }
            withStudio {
                openThemes()
                expectLandscape(false)
                click(label)
                expectLandscape(true)
                assertEquals(before + (key to true), preferences.all)
            }
        } finally {
            val editor = preferences.edit().putString("mode", mode)
            if (original is Boolean) editor.putBoolean(key, original) else editor.remove(key)
            assertTrue(editor.commit())
        }
    }

    private fun openSettings() {
        if (current().any { it.matches(app.getString(R.string.studio_open_navigation)) }) click(app.getString(R.string.studio_open_navigation))
        click(app.getString(R.string.studio_settings_title))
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
                selectRadio(app.getString(R.string.studio_settings_theme_mist))
                // The compact page still exposes wallpaper choice. Disclosure is UI-only:
                // opening, closing and reopening it must not write any theme preference.
                val saved = preferences.all.toMap()
                assertDisclosure(false)
                capture("appearance-compact")
                expandWallpaperSettings()
                val opacity = app.getString(R.string.studio_glass_opacity)
                themeItem(opacity)
                find(opacity) { it.rangeInfo != null }
                capture("appearance-expanded")
                themeItem(advanced)
                click(advanced)
                assertDisclosure(false)
                assertTrue(current().none { it.matches(opacity) })
                assertEquals(saved, preferences.all)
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

    /** Real storage + real gallery/system controls, only on an explicitly disposable phone install. */
    @Test fun advancedPhotoAndSystemControlsKeepBothCropsAndEffects() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioUiEmpty") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 && app.resources.configuration.screenWidthDp < 600)
        val prefs = app.getSharedPreferences("studio-theme", Context.MODE_PRIVATE)
        val values = mapOf(
            "mode" to "sketchbook", "sketchbook-system-wallpaper" to false,
            "sketchbook-system-wallpaper-brightness" to 37,
            "photo-transparency" to 36, "photo-blur" to 18,
            "photo-crop-portrait" to "0.3,0.4,1.5", "photo-crop-landscape" to "0.7,0.6,2.0",
        )
        val old = prefs.all.filterKeys { it in values }
        fun write(valuesToSet: Map<String, *>) {
            val edit = prefs.edit()
            for (key in values.keys) {
                when (val value = valuesToSet[key]) {
                    is String -> edit.putString(key, value)
                    is Int -> edit.putInt(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                    null -> edit.remove(key)
                    else -> error("Unexpected fixture type for $key")
                }
            }
            assertTrue(edit.commit())
        }
        check(old.values.all { it is String || it is Int || it is Boolean })
        // Do not read, replace or delete an existing user's wallpaper.
        val file = File(app.noBackupFilesDir, "studio-workspace.webp")
        check(file.createNewFile()) { "Refusing to overwrite existing wallpaper" }
        try {
            val bitmap = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.drawColor(Color.rgb(71, 87, 129))
                canvas.drawCircle(180f, 125f, 65f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(244, 190, 101) })
                file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, it)) }
            } finally {
                bitmap.recycle()
            }
            write(values)
            withStudio(phone = true) {
                openThemes()
                val crop = app.getString(R.string.photo_crop)
                val alpha = app.getString(R.string.photo_transparency)
                val blur = app.getString(R.string.photo_blur)
                val brightness = app.getString(R.string.wallpaper_brightness)
                val source = app.getString(R.string.studio_system_wallpaper)
                fun progress(label: String, expected: Float) {
                    themeItem(label)
                    find(label) { it.rangeInfo?.current == expected }
                }
                assertDisclosure(false)
                themeItem(app.getString(R.string.photo_replace))
                capture("wallpaper-photo-compact")
                expandWallpaperSettings()
                progress(alpha, 36f)
                progress(blur, 18f)
                capture("wallpaper-photo-controls")
                themeItem(crop)
                click(crop)
                val zoom = app.getString(R.string.photo_crop_zoom)
                progress(zoom, 1.5f)
                val landscape = app.getString(R.string.photo_crop_landscape)
                themeItem(landscape)
                click(landscape)
                progress(zoom, 2f)
                back() // Do not apply the editor draft.
                themeItem(advanced)
                click(advanced)
                assertDisclosure(false)

                // Enable only the app's opt-in while its Settings dialog is open.
                themeItem(source)
                click(source)
                find(source) { it.isCheckable && it.chosen() }
                assertDisclosure(false)
                expandWallpaperSettings()
                progress(brightness, 37f)
                themeItem(source)
                click(source)
                find(source) { it.isCheckable && !it.chosen() }
                progress(alpha, 36f)
                progress(blur, 18f)
                assertEquals(values, prefs.all.filterKeys { it in values })
            }
        } finally {
            write(old)
            check(file.delete()) { "Disposable wallpaper fixture was not removed" }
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
                assertTrue(selected(app.getString(R.string.studio_settings_theme_native)))
                val choices = linkedMapOf(
                    app.getString(R.string.studio_settings_theme_light) to "light", app.getString(R.string.studio_settings_theme_dark) to "dark", app.getString(R.string.studio_settings_theme_mist) to "glass",
                    app.getString(R.string.studio_settings_theme_native) to "native", app.getString(R.string.studio_settings_theme_sketchbook) to "sketchbook",
                )
                for ((label, wire) in choices) {
                    selectRadio(label)
                    assertEquals(wire, preferences.getString("mode", null))
                    for (candidate in choices.keys) assertEquals(candidate, candidate == label, selected(candidate))
                }
                click(app.getString(R.string.studio_settings_back))
                scrollTo(app.getString(R.string.studio_settings_theme))
                click(app.getString(R.string.studio_settings_close))
                find(app.getString(R.string.studio_home_task_input))
            }
            withStudio {
                openThemes()
                assertTrue(selected(app.getString(R.string.studio_settings_theme_sketchbook)))
                click(app.getString(R.string.studio_settings_close))
            }
        } finally {
            assertTrue(preferences.edit().putString("mode", original).commit())
        }
    }
}
