package dev.aah.lab

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioGlassTest {
    @Test fun landscapeYieldsToUserWallpaperAndAccessibilityWithoutChangingTheTheme() {
        for (mode in StudioThemeMode.entries) for (dark in listOf(false, true)) {
            val v = studioVisuals(mode, dark)
            assertEquals(mode != StudioThemeMode.SKETCHBOOK, v.showLandscape(true, false, false))
            assertFalse(v.showLandscape(false, false, false))
            assertFalse(v.showLandscape(true, true, false))
            assertFalse(v.showLandscape(true, false, true))
            assertFalse(studioVisuals(mode, dark, highContrast = true).showLandscape(true, false, false))
        }
        val opaque = studioVisuals(StudioThemeMode.MIST, false, mist = StudioMistAppearance(opacity = 100))
        assertFalse(opaque.showLandscape(true, false, false))
    }

    @Test fun highContrastAndPaperNeverReflectContentBehindTheWindow() {
        for (mode in StudioThemeMode.entries) for (dark in listOf(false, true)) {
            val v = studioVisuals(mode, dark, highContrast = mode != StudioThemeMode.SKETCHBOOK)
            for (role in StudioGlassRole.entries) {
                val paint = v.glassPaint(role, tint = Color.Transparent, imageAlpha = 1f)
                assertEquals(1f, paint.fill.alpha)
                assertEquals(0f, paint.highlight.alpha)
                assertEquals(0f, paint.reflection.alpha)
                if (v.highContrast) assertEquals(v.colors.onSurface, paint.edge)
            }
        }
    }

    @Test fun frostIsSharedByTheLargePanesOnlyAndDepthKeepsAVisibleEdge() {
        assertEquals(setOf(StudioGlassRole.Reader, StudioGlassRole.Toolbar, StudioGlassRole.Composer,
            StudioGlassRole.Sidebar, StudioGlassRole.Dock),
            StudioGlassRole.entries.filter { it.frosted }.toSet())
        val shallow = studioVisuals(StudioThemeMode.MIST, false, mist = StudioMistAppearance(depth = 0))
        val deep = studioVisuals(StudioThemeMode.MIST, false, mist = StudioMistAppearance(depth = 100))
        for (role in StudioGlassRole.entries) {
            assertTrue(deep.glassPaint(role).edge.alpha > shallow.glassPaint(role).edge.alpha)
        }
    }

    @Test fun wallpaperKeepsSmallTextReadableAtEveryBrightnessIncludingExtremePhotos() {
        val surfaces = listOf(StudioGlassRole.Reader, StudioGlassRole.Toolbar, StudioGlassRole.Composer,
            StudioGlassRole.Sidebar, StudioGlassRole.Dock)
        for (mode in StudioThemeMode.entries) for (dark in listOf(false, true)) {
            val v = studioVisuals(mode, dark)
            if (!v.useGlass) continue
            val photo = if (v.isDark) Color.White else Color.Black
            for (role in surfaces) for (intensity in 0..100) {
                val alpha = intensity / 100f
                val paint = v.glassPaint(role, imageAlpha = alpha)
                val backdrop = photo.copy(alpha = alpha).compositeOver(v.colors.background)
                val base = paint.fill.compositeOver(backdrop)
                val highlights = paint.highlight.compositeOver(base)
                val caption = if (role == StudioGlassRole.Composer) v.composerMuted else v.colors.onSurfaceVariant
                for (bg in listOf(base, highlights, paint.reflection.compositeOver(base),
                    paint.reflection.compositeOver(highlights))) {
                    for (ink in listOf(v.colors.onSurface, caption)) {
                        val a = ink.compositeOver(bg).luminance()
                        val b = bg.luminance()
                        val ratio = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
                        assertTrue("$mode dark=$dark $role photo=$intensity% $ink on $bg: $ratio", ratio >= 4.5f)
                    }
                }
            }
        }
    }
}
