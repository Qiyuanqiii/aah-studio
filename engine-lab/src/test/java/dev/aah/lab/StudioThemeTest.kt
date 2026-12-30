package dev.aah.lab

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import dev.aah.lab.StudioThemeMode.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioThemeTest {
    @Test fun movingGlassMasksUnderlyingForegroundWithoutChangingOtherThemes() {
        for (mode in StudioThemeMode.entries) {
            assertEquals(mode == StudioThemeMode.MIST,
                studioMasksMovingGlassPanels(mode, highContrast = false, moving = true))
            assertFalse(studioMasksMovingGlassPanels(mode, highContrast = true, moving = true))
            assertFalse(studioMasksMovingGlassPanels(mode, highContrast = false, moving = false))
        }
    }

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
        assertEquals(listOf(R.string.studio_settings_theme_native, R.string.studio_settings_theme_light,
            R.string.studio_settings_theme_dark, R.string.studio_settings_theme_mist, R.string.studio_settings_theme_sketchbook),
            StudioThemeMode.entries.map { it.labelRes })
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
        check(MIST, true, Color(0xFFF1F2F5), Color(0xFFF9F9FA), Color(0xFFE8E9ED))
        check(SKETCHBOOK, false, Color(0xFF343434), Color(0xFF222222), Color(0xFF555555))
        assertEquals(Color(0xFFF3F3F3).copy(alpha = .98f), studioVisuals(LIGHT, true).disabledSendBackground)
        assertEquals(Color(0xFF303030).copy(alpha = .98f), studioVisuals(DARK, false).disabledSendBackground)
        assertEquals(Color.White.copy(alpha = .09995f), studioVisuals(MIST, false).disabledSendBackground)
        assertEquals(Color(0xFFE4E4E4), studioVisuals(SKETCHBOOK, true).disabledSendBackground)
    }

    @Test fun mistLayersTranslucentControlsOverASolidBacking() {
        val mist = studioVisuals(MIST, systemDark = false)
        assertEquals(Color(0xFF24252A), mist.colors.surface)
        assertEquals(Color(0xFF303438).copy(alpha = .20f), mist.mistBackdropTint)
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

    @Test fun missingMalformedAndOutOfRangeMistPreferencesAreHandledSeparately() {
        assertEquals(StudioMistAppearance(20, 11), StudioMistAppearance.fromPreferences(null, null))
        assertEquals(StudioMistAppearance(20, 84), StudioMistAppearance.fromPreferences("90", 84))
        assertEquals(StudioMistAppearance(65, 11), StudioMistAppearance.fromPreferences(65, false))
        assertEquals(StudioMistAppearance(0, 100), StudioMistAppearance.fromPreferences(-5, 143))
        assertEquals(StudioMistAppearance(100, 0), StudioMistAppearance.fromPreferences(113, -1))
    }

    @Test fun opacityChangesOnlyTheWindowTintWhileDepthChangesOnlyLayers() {
        val tint = Color(0xFF303438)
        val default = studioVisuals(MIST, false)
        val clear = studioVisuals(MIST, false, mist = StudioMistAppearance(0, 11))
        val opaque = studioVisuals(MIST, false, mist = StudioMistAppearance(100, 11))
        assertEquals(tint.copy(alpha = 0f), clear.mistBackdropTint)
        assertEquals(tint, opaque.mistBackdropTint)
        assertEquals(default, clear.copy(mistBackdropTint = default.mistBackdropTint))
        assertEquals(default, opaque.copy(mistBackdropTint = default.mistBackdropTint))

        val flat = studioVisuals(MIST, false, mist = StudioMistAppearance(20, 0))
        val deep = studioVisuals(MIST, false, mist = StudioMistAppearance(20, 100))
        assertEquals(flat.mistBackdropTint, deep.mistBackdropTint)
        assertEquals(flat.colors.onSurface, deep.colors.onSurface)
        assertEquals(1f, deep.colors.surface.alpha)
        assertEquals(1f, deep.colors.surfaceContainerLowest.alpha)
        assertEquals(1f, deep.colors.surfaceContainerLow.alpha)
        assertTrue(deep.panel.alpha > flat.panel.alpha)
        assertTrue(deep.colors.outline.alpha > flat.colors.outline.alpha)
        assertTrue(deep.colors.outlineVariant.alpha > flat.colors.outlineVariant.alpha)
    }

    @Test fun mistPreferencesDoNotAffectOtherThemesOrHighContrastFallback() {
        val extremes = StudioMistAppearance(0, 100)
        for (mode in StudioThemeMode.entries.filterNot { it == MIST }) {
            for (dark in listOf(true, false)) {
                assertEquals(studioVisuals(mode, dark), studioVisuals(mode, dark, mist = extremes))
            }
        }
        val fallback = studioVisuals(MIST, false, highContrast = true, mist = extremes)
        val defaults = studioVisuals(MIST, false, highContrast = true)
        assertEquals(Color.Transparent, fallback.mistBackdropTint)
        assertEquals(fallback.colors.surface, fallback.colors.background)
        assertEquals(defaults.composer, fallback.composer)
        assertEquals(defaults.panel, fallback.panel)
        assertEquals(defaults.colors.outline, fallback.colors.outline)
    }

    @Test fun mistTextStaysReadableAgainstTheBrightestAllowedLocalBackdrop() {
        // Every gradient stop and glow is darker than this per-channel bound.
        val brightest = Color(0xFF5B5B5B)
        // Test all depths at both tint extremes: compositing an intermediate tint
        // against the upper bound cannot make any channel brighter than the 0% end.
        for (opacity in listOf(0, 100)) for (depth in 0..100) {
            val v = studioVisuals(MIST, systemDark = false, mist = StudioMistAppearance(opacity, depth))
            val backdrop = v.mistBackdropTint.compositeOver(brightest)
            fun check(role: String, ink: Color, base: Color) {
                val fg = ink.compositeOver(base).luminance()
                val bg = base.luminance()
                val ratio = (maxOf(bg, fg) + .05f) / (minOf(bg, fg) + .05f)
                assertTrue("$role opacity=$opacity depth=$depth: $ratio", ratio >= 4.5f)
            }
            check("backdrop caption", v.colors.onSurfaceVariant, backdrop)
            check("panel caption", v.colors.onSurfaceVariant, v.panel.compositeOver(backdrop))
            check("reading caption", v.colors.onSurfaceVariant, v.readingPanel.compositeOver(backdrop))
            check("prompt", v.colors.onSurface, v.bubble.compositeOver(backdrop))
            check("composer", v.composerMuted, v.composer.compositeOver(backdrop))
            check("segment", v.onSegment, v.segment.compositeOver(v.track.compositeOver(backdrop)))
        }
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
