package dev.aah.lab

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import dev.aah.lab.StudioThemeMode.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioThemeTest {
    @Test fun missingOrUnknownPreferencesKeepTheOriginalPurpleTheme() {
        for (value in listOf(null, "", "system", "future-theme")) {
            assertEquals(NATIVE, StudioThemeMode.fromPreference(value))
        }
        val day = studioVisuals(NATIVE, systemDark = false)
        val night = studioVisuals(NATIVE, systemDark = true)
        assertEquals(false, day.isDark)
        assertEquals(true, night.isDark)
        assertEquals(Color(0xFF604CE3), day.colors.primary)
        assertEquals(Color(0xFFCAC0FF), night.colors.primary)
        assertEquals(Color(0xFFFAFAFC), day.colors.background)
        assertEquals(Color(0xFF17191B), night.colors.background)
    }

    @Test fun eachChoiceRoundTripsItsOwnStablePreference() {
        assertEquals(listOf("原生", "浅色", "深色", "雾透", "速写本"), StudioThemeMode.entries.map { it.label })
        assertEquals(listOf("native", "light", "dark", "glass", "sketchbook"), StudioThemeMode.entries.map { it.wire })
        for (mode in StudioThemeMode.entries) assertEquals(mode, StudioThemeMode.fromPreference(mode.wire))
    }

    @Test fun explicitPalettesOverrideTheSystemInBothDirections() {
        fun check(mode: StudioThemeMode, dark: Boolean, accent: Color, text: Color, muted: Color) {
            for (systemDark in listOf(false, true)) {
                val visual = studioVisuals(mode, systemDark)
                assertEquals(mode, visual.mode)
                assertEquals(dark, visual.isDark)
                assertEquals(accent, visual.colors.primary)
                assertEquals(text, visual.colors.onSurface)
                assertEquals(muted, visual.colors.onSurfaceVariant)
                assertEquals(if (mode == MIST) accent else muted, visual.composerMuted)
            }
        }
        check(LIGHT, false, Color(0xFF303030), Color(0xFF202020), Color(0xFF616161))
        check(DARK, true, Color(0xFFF4F4F4), Color(0xFFF8F8F8), Color(0xFFC3C3C3))
        check(MIST, true, Color(0xFFF1F2F5), Color(0xFFF9F9FA), Color(0xFFD7D8DD))
        check(SKETCHBOOK, false, Color(0xFF343434), Color(0xFF222222), Color(0xFF555555))
        assertEquals(Color(0xFFF3F3F3).copy(alpha = .98f), studioVisuals(LIGHT, true).disabledSendBackground)
        assertEquals(Color(0xFF303030).copy(alpha = .98f), studioVisuals(DARK, false).disabledSendBackground)
        assertEquals(Color.White.copy(alpha = .09995f), studioVisuals(MIST, false).disabledSendBackground)
        assertEquals(Color(0xFFE4E4E4), studioVisuals(SKETCHBOOK, true).disabledSendBackground)
    }

    @Test fun mistLayersTranslucentControlsOverASolidBacking() {
        val mist = studioVisuals(MIST, systemDark = false)
        assertEquals(Color(0xFF24252A), mist.colors.surface)
        assertEquals(Color(0xFF28292E).copy(alpha = .68153f), mist.composer)
        assertEquals(Color(0xFFF1F2F5).copy(alpha = .1954f), mist.composerBorder)
        assertEquals(Color(0xFFF1F2F5).copy(alpha = .58f), mist.composerFocus)
        assertEquals(Color(0xFF1B2027), mist.terminal)
        assertEquals(Color(0xFFEEF5FB), mist.onTerminal)
        assertEquals(Color.White.copy(alpha = .03495f), mist.panel)
        assertEquals(Color(0xFF46474C).copy(alpha = .8044f), mist.selection)
        val solid = studioVisuals(MIST, systemDark = false, highContrast = true)
        assertEquals(1f, solid.panel.alpha)
        assertEquals(1f, solid.composer.alpha)
        assertEquals(solid.colors.primary, solid.composerFocus)
    }

    @Test fun sketchbookUsesWhitePaperAndGraphiteRatherThanTheLightPalette() {
        val book = studioVisuals(SKETCHBOOK, systemDark = true)
        assertEquals(Color.White, book.composer)
        assertEquals(Color(0xFF393939), book.composerBorder)
        assertEquals(Color(0xFF222222), book.composerFocus)
        assertEquals(Color(0xFFF7F7F7), book.sidebar)
        assertEquals(Color(0xFFE4E4E4), book.selection)
        assertEquals(Color(0xFF232323), book.action)
        assertEquals(Color.White, book.onAction)
        assertEquals(Color.White, studioVisuals(LIGHT, systemDark = true).action)
    }

    @Test fun bodyTextAndActiveControlsRemainReadableOnTheirCompositedSurfaces() {
        for (mode in StudioThemeMode.entries) for (dark in listOf(false, true)) {
            val v = studioVisuals(mode, dark)
            val colors = v.colors
            fun check(role: String, foreground: Color, background: Color) {
                val base = background.compositeOver(colors.surface)
                val fg = foreground.compositeOver(base).luminance()
                val bg = base.luminance()
                val ratio = (maxOf(bg, fg) + .05f) / (minOf(bg, fg) + .05f)
                assertTrue("$mode systemDark=$dark $role: $ratio", ratio >= 4.5f)
            }
            check("body", colors.onSurface, colors.surface)
            check("secondary text", colors.onSurfaceVariant, colors.surface)
            check("composer", colors.onSurface, v.composer)
            check("terminal", v.onTerminal, v.terminal)
            check("action", v.onAction, v.action)
            check("selection", v.onSelection, v.selection)
            check("segment", v.onSegment, v.segment.compositeOver(v.track))
            check("danger action", v.onDangerAction, v.dangerAction)
            check("diff addition", v.onDiffAdded, v.diffAdded)
            check("diff removal", v.onDiffRemoved, v.diffRemoved)
            if (mode == MIST) {
                // Brightest upper highlight of the glass gradient, before control layers.
                val highlight = Color(0xFF5A595B)
                check("glass caption", colors.onSurfaceVariant, highlight)
                check("glass input", colors.onSurface, v.composer.compositeOver(highlight))
            }
        }
    }
}
