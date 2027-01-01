package dev.aah.lab

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioToolFrameTest {
    @Test fun promptsAndMenusMaskBackgroundTextAndKeepTheActionLabelsReadable() {
        for (mode in StudioThemeMode.entries) for (dark in listOf(false, true)) for (contrast in listOf(false, true)) {
            val visual = studioVisuals(mode, systemDark = dark, highContrast = contrast)
            val colors = visual.colors
            for (role in listOf(StudioGlassRole.Dialog, StudioGlassRole.Menu)) {
                val paint = visual.glassPaint(role)
                assertEquals(1f, paint.fill.alpha)
                val shine = paint.highlight.compositeOver(paint.fill)
                val backgrounds = listOf(paint.fill, shine, paint.reflection.compositeOver(paint.fill),
                    paint.reflection.compositeOver(shine))
                for (background in backgrounds) {
                    for (ink in listOf(colors.onSurface, colors.onSurfaceVariant, colors.primary, colors.error)) {
                        checkContrast(ink, background, "$mode dark=$dark contrast=$contrast $role")
                    }
                    checkContrast(visual.onSelection, visual.selection.compositeOver(background), "$mode selected item")
                }
            }
        }
    }

    private fun checkContrast(ink: Color, background: Color, label: String) {
        val fg = ink.compositeOver(background).luminance()
        val bg = background.luminance()
        val ratio = (maxOf(bg, fg) + .05f) / (minOf(bg, fg) + .05f)
        assertTrue("$label $ink over $background has contrast $ratio", ratio >= 4.5f)
    }

    @Test fun floatingPhoneKeepsTheSearchAndEditorContentWidth() {
        for (width in listOf(320, 360, 591, 592, 719)) {
            val frame = studioToolFrame(width.dp, 1200.dp, 920.dp, fullScreen = false)
            assertTrue(frame.floating)
            assertFalse(frame.wide)
            assertEquals((width - 32).dp, width.dp - (frame.margin + frame.inset) * 2)
        }
    }

    @Test fun tinyWindowsAndLandscapeKeyboardReclaimTheMargin() {
        assertFalse(studioToolFrame(319.dp, 600.dp, 600.dp, false).floating)
        val portrait = studioToolFrame(384.dp, 720.dp, 340.dp, false)
        val keyboard = studioToolFrame(384.dp, 720.dp, 339.dp, false)
        assertTrue(portrait.floating)
        assertTrue(keyboard.short)
        assertFalse(keyboard.floating)
        assertEquals(0.dp, keyboard.verticalMargin)
        assertEquals(portrait.margin + portrait.inset, keyboard.inset)
    }

    @Test fun aWideWindowStaysCenteredAndKeepsItsColumnsWhenTyping() {
        assertFalse(studioToolFrame(720.dp, 619.dp, 619.dp, false).wide)
        val wide = studioToolFrame(720.dp, 620.dp, 620.dp, false)
        val typing = studioToolFrame(720.dp, 620.dp, 300.dp, false)
        assertTrue(wide.wide)
        assertTrue(typing.floating)
        assertEquals(24.dp, wide.margin)
        assertEquals(wide.margin, typing.margin)
        assertEquals(wide.inset, typing.inset)
        assertTrue(typing.verticalMargin < wide.verticalMargin)
    }

    @Test fun explicitFullScreenAlwaysUsesTheAvailableWindow() {
        for (width in listOf(360, 1280)) {
            val frame = studioToolFrame(width.dp, 800.dp, 800.dp, fullScreen = true)
            assertFalse(frame.wide)
            assertFalse(frame.floating)
            assertEquals(16.dp, frame.inset)
        }
    }
}
