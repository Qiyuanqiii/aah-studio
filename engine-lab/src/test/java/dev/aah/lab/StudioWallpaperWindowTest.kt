package dev.aah.lab

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class StudioWallpaperWindowTest {
    @Test fun wallpaperIsExplicitlyOptInAndFailsClosed() {
        val default = StudioMistAppearance()
        assertEquals(false, default.useSystemWallpaper)
        assertEquals(false, StudioMistAppearance.fromPreferences(0, 0, "true").useSystemWallpaper)
        val on = StudioMistAppearance.fromPreferences(0, 0, true)
        assertTrue(on.useSystemWallpaper)
        for (version in 30..33) assertNull(studioWallpaperTint(version, StudioThemeMode.MIST, false, false, on))
        for (mode in StudioThemeMode.entries.filterNot { it == StudioThemeMode.MIST }) {
            assertNull(studioWallpaperTint(36, mode, false, false, on))
        }
        assertNull(studioWallpaperTint(36, StudioThemeMode.MIST, false, false, default))
        assertNull(studioWallpaperTint(36, StudioThemeMode.MIST, true, false, on))
        assertNull(studioWallpaperTint(36, StudioThemeMode.MIST, false, true, on))
        assertNull(studioWallpaperTint(36, StudioThemeMode.MIST, false, false, on.copy(opacity = 100)))
        assertEquals(0xEE303438.toInt(), studioWallpaperTint(34, StudioThemeMode.MIST, false, false, on))
    }

    @Test fun tintStaysDarkAndIndependentOfDepthAtEveryUserSetting() {
        var prior = 238
        for (opacity in 0..99) {
            val clear = StudioMistAppearance(opacity, 0, useSystemWallpaper = true)
            val flat = requireNotNull(studioWallpaperTint(36, StudioThemeMode.MIST, false, false, clear))
            val deep = studioWallpaperTint(36, StudioThemeMode.MIST, false, false, clear.copy(depth = 100))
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
            val appearance = StudioMistAppearance(0, depth, useSystemWallpaper = true)
            val visual = studioWallpaperVisuals(studioVisuals(StudioThemeMode.MIST, false, mist = appearance))
            val tint = Color(requireNotNull(studioWallpaperTint(36, StudioThemeMode.MIST, false, false, appearance)))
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
