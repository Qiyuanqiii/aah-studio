package dev.aah.lab

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class StudioWallpaperWindowTest {
    private val mist = StudioMistAppearance(opacity = 0, depth = 0)
    private val on = StudioSystemWallpaper(true, StudioThemeMode.MIST.defaultWallpaperBrightness)

    @Test fun wallpaperIsExplicitlyOptInAndFailsClosedForEachTheme() {
        for (mode in StudioThemeMode.entries) {
            val default = StudioSystemWallpaper.read(mode, emptyMap<String, Any>())
            assertEquals(false, default.enabled)
            assertEquals(false, StudioSystemWallpaper.read(mode, mapOf(mode.wallpaperKey to "true")).enabled)
            for (api in 30..33) assertNull(studioWallpaperTint(api, mode, false, false, on, mist))
            assertNull(studioWallpaperTint(36, mode, false, false, default, mist))
            assertNull(studioWallpaperTint(36, mode, true, false, on, mist))
            assertNull(studioWallpaperTint(36, mode, false, true, on, mist))
            assertTrue(studioWallpaperTint(34, mode, false, false, on, mist) != null)
            val opaque = studioWallpaperTint(36, mode, false, false, on, mist.copy(opacity = 100))
            assertEquals(mode == StudioThemeMode.MIST, opaque == null)
        }
        assertEquals(0xEE303438.toInt(), studioWallpaperTint(34, StudioThemeMode.MIST, false, false, on, mist))
    }

    @Test fun oldMistSwitchAndNewThemeBrightnessAreIndependent() {
        val data = mapOf("mist-system-wallpaper" to true, "light-system-wallpaper-brightness" to 88,
            "native-system-wallpaper-brightness" to -1, "dark-system-wallpaper-brightness" to 120)
        assertEquals(on, StudioSystemWallpaper.read(StudioThemeMode.MIST, data))
        assertEquals(StudioSystemWallpaper(false, 88), StudioSystemWallpaper.read(StudioThemeMode.LIGHT, data))
        assertEquals(0, StudioSystemWallpaper.read(StudioThemeMode.NATIVE, data).brightness)
        assertEquals(100, StudioSystemWallpaper.read(StudioThemeMode.DARK, data).brightness)
        for (target in StudioThemeMode.entries) for (mode in StudioThemeMode.entries) {
            val onlyOne = mapOf(target.wallpaperKey to true)
            assertEquals(mode == target, StudioSystemWallpaper.read(mode, onlyOne).enabled)
        }
    }

    @Test fun brightnessRevealsTheWallpaperMonotonicallyAndGlassOpacityOnlyAffectsMist() {
        for (mode in StudioThemeMode.entries) for (opacity in 0..99) {
            var last = 255
            for (brightness in 0..100) {
                val tint = requireNotNull(studioWallpaperTint(34, mode, false, false,
                    on.copy(brightness = brightness), mist.copy(opacity = opacity)))
                val alpha = tint ushr 24
                assertTrue(alpha <= last)
                if (brightness == 0) assertEquals(255, alpha)
                if (mode != StudioThemeMode.MIST) assertEquals(255 - (brightness * 255 + 50) / 100, alpha)
                last = alpha
            }
            if (opacity == 0) assertEquals(0, last)
        }
    }

    @Test fun brighterWallpaperKeepsLocalTextBackingAndMistDefaults() {
        for (mode in StudioThemeMode.entries) for (brightness in 0..100) {
            val alpha = systemWallpaperBacking(mode, brightness)
            assertTrue(alpha in 0f..1f)
            if (mode == StudioThemeMode.MIST && brightness <= 7) assertEquals(0f, alpha, 0f)
            val tint = requireNotNull(studioWallpaperTint(34, mode, false, false, on.copy(brightness = brightness), mist))
            val visible = (255 - (tint ushr 24)) / 255f
            assertTrue(visible * (1 - alpha) <= .071f)
        }
    }

    @Test fun defaultMistTintKeepsItsOriginalContrastAtEveryGlassSetting() {
        var prior = 238
        for (opacity in 0..99) {
            val clear = StudioMistAppearance(opacity, 0)
            val flat = requireNotNull(studioWallpaperTint(36, StudioThemeMode.MIST, false, false, on, clear))
            val deep = studioWallpaperTint(36, StudioThemeMode.MIST, false, false, on, clear.copy(depth = 100))
            val alpha = flat ushr 24
            assertEquals(flat, deep)
            assertEquals(0x303438, flat and 0xFFFFFF)
            assertTrue(alpha in prior..254)
            prior = alpha
        }
        assertEquals(254, prior)
    }

    @Test fun whiteWallpaperWithLinearOrSRgbBlendingKeepsGlassRelevantTextReadable() {
        for (depth in 0..100) for (linear in listOf(false, true)) {
            val appearance = StudioMistAppearance(0, depth)
            val visual = studioWallpaperVisuals(studioVisuals(StudioThemeMode.MIST, false, mist = appearance))
            val tint = Color(requireNotNull(studioWallpaperTint(36, StudioThemeMode.MIST, false, false, on, appearance)))
            val backdrop = Color.White.channels().cover(tint, linear)
            fun check(role: String, text: Color, background: List<Double>) {
                val fg = text.channels().luminance()
                val bg = background.luminance()
                val ratio = (maxOf(fg, bg) + .05) / (minOf(fg, bg) + .05)
                assertTrue("$role depth=$depth linear=$linear contrast=$ratio", ratio >= 4.5)
            }
            check("primary", visual.colors.onSurface, backdrop)
            check("caption", visual.colors.onSurfaceVariant, backdrop)
            check("error", visual.colors.error, backdrop)
            check("warning", visual.warning, backdrop)
            check("success", visual.success, backdrop)
            check("panel", visual.colors.onSurfaceVariant, backdrop.cover(visual.panel, linear))
            check("bubble", visual.colors.onSurface, backdrop.cover(visual.bubble, linear))
            check("composer", visual.composerMuted, backdrop.cover(visual.composer, linear))
            check("selection", visual.onSelection, backdrop.cover(visual.selection, linear))
            check("segment", visual.onSegment, backdrop.cover(visual.track, linear).cover(visual.segment, linear))
        }
    }

    private fun Color.channels() = listOf(red.toDouble(), green.toDouble(), blue.toDouble())

    private fun List<Double>.cover(overlay: Color, linear: Boolean) = zip(overlay.channels()) { base, fill ->
        val a = overlay.alpha.toDouble()
        if (linear) encoded(luminanceChannel(fill) * a + luminanceChannel(base) * (1 - a))
        else fill * a + base * (1 - a)
    }

    private fun List<Double>.luminance() = this.zip(listOf(.2126, .7152, .0722))
        .sumOf { (channel, weight) -> luminanceChannel(channel) * weight }

    private fun luminanceChannel(value: Double) =
        if (value <= .04045) value / 12.92 else ((value + .055) / 1.055).pow(2.4)

    private fun encoded(value: Double) = if (value <= .0031308) 12.92 * value else 1.055 * value.pow(1.0 / 2.4) - .055
}
