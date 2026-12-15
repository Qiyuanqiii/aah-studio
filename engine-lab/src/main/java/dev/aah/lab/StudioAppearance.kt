package dev.aah.lab

import android.view.Window
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

/** Floating windows leave the system bars over the dimmed scrim, not the window surface. */
@Composable
internal fun StudioSystemBars(window: Window?, floating: Boolean = false) {
    if (window == null) return
    val view = LocalView.current
    val darkIcons = !floating && !LocalStudioVisuals.current.isDark
    SideEffect {
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = darkIcons
            isAppearanceLightNavigationBars = darkIcons
        }
    }
}

@Composable
internal fun StudioThemePicker() {
    val current = LocalStudioVisuals.current
    val select = LocalStudioThemeSelect.current
    val systemDark = isSystemInDarkTheme()
    val colors = MaterialTheme.colorScheme
    val label = MaterialTheme.typography.labelLarge
    val shape = RoundedCornerShape(12.dp)
    Text("选择后自动保存。原生保留紫色，明暗跟随系统。", style = MaterialTheme.typography.bodyMedium,
        color = colors.onSurfaceVariant)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Reserve room for the longest label, radio mark and padding. Never shrink the hit area.
        val gap = 8.dp
        val minimum = with(LocalDensity.current) { label.fontSize.toDp() * 3 } + 40.dp
        val columns = listOf(5, 3, 2, 1).first { maxWidth >= minimum * it + gap * (it - 1) || it == 1 }
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(gap)) {
            StudioThemeMode.entries.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    row.forEach { mode ->
                        val selected = mode == current.mode
                        val preview = remember(mode, systemDark, current.highContrast) {
                            studioVisuals(mode, systemDark, highContrast = current.highContrast)
                        }
                        Column(
                            Modifier.weight(1f).heightIn(min = 48.dp)
                                .background(if (selected) current.selection else Color.Transparent, shape)
                                .then(if (selected) Modifier.border(1.dp, current.onSelection, shape) else Modifier)
                                .studioControl(shape, selected, role = Role.RadioButton, pressedScale = .98f) {
                                    if (!selected) select(mode)
                                }.padding(7.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ThemeWindow(preview)
                            Row(verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                RadioButton(selected, onClick = null)
                                Text(mode.label, style = label,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (selected) current.onSelection else colors.onSurface)
                            }
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

// Miniature workspace, drawn locally from the same palette. No extra focus targets or screenshots.
@Composable
private fun ThemeWindow(visual: StudioVisuals) {
    val shape = RoundedCornerShape(10.dp)
    val colors = visual.colors
    Canvas(Modifier.widthIn(max = 140.dp).fillMaxWidth().aspectRatio(1.5f)
        .clip(shape).studioWindowBackground(visual).border(1.dp, colors.outlineVariant, shape)) {
        scale(size.width / 120f, size.height / 80f, pivot = Offset.Zero) {
            fun pane(x: Float, width: Float, fill: Color) {
                drawRoundRect(fill, Offset(x, 5f), Size(width, 70f), CornerRadius(5f))
                drawRoundRect(colors.outlineVariant, Offset(x, 5f), Size(width, 70f), CornerRadius(5f),
                    style = Stroke(1f))
            }
            fun line(x: Float, y: Float, width: Float, alpha: Float = .28f) {
                drawLine(colors.onSurface.copy(alpha = alpha), Offset(x, y), Offset(x + width, y), 2f, StrokeCap.Round)
            }
            pane(5f, 27f, visual.sidebar)
            pane(36f, 79f, visual.panel)
            drawRoundRect(colors.primary, Offset(11f, 11f), Size(12f, 12f), CornerRadius(3f))
            line(12f, 33f, 13f)
            line(12f, 39f, 10f)
            line(12f, 45f, 12f)
            line(62f, 16f, 43f, .72f)
            line(46f, 25f, 33f)
            line(46f, 31f, 47f, .72f)
            line(46f, 37f, 34f)
            line(46f, 43f, 28f, .72f)
            if (visual.mode == StudioThemeMode.SKETCHBOOK) {
                drawCircle(colors.onSurface, 6f, Offset(94f, 38f), style = Stroke(2f))
                drawLine(colors.onSurface, Offset(98f, 42f), Offset(104f, 48f), 3f, StrokeCap.Round)
            }
            drawRoundRect(visual.composer, Offset(43f, 53f), Size(65f, 16f), CornerRadius(5f))
            drawRoundRect(visual.composerBorder, Offset(43f, 53f), Size(65f, 16f), CornerRadius(5f), style = Stroke(1f))
            line(49f, 59f, 22f)
            drawCircle(colors.primary, 3f, Offset(101f, 63f))
        }
    }
}
