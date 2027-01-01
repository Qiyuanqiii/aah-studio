package dev.aah.lab

import android.os.Build
import android.view.Window
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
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
    val mist = LocalStudioMistAppearance.current
    val systemDark = isSystemInDarkTheme()
    val colors = MaterialTheme.colorScheme
    val label = MaterialTheme.typography.labelLarge
    val shape = RoundedCornerShape(12.dp)
    Text(stringResource(R.string.studio_theme_hint), style = MaterialTheme.typography.bodyMedium,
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
                        val appearance = if (mode == StudioThemeMode.MIST) mist else StudioMistAppearance()
                        val preview = remember(mode, systemDark, current.highContrast, appearance) {
                            studioVisuals(mode, systemDark, highContrast = current.highContrast, mist = appearance)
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
                                Text(stringResource(mode.labelRes), style = label,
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
    StudioWallpaperControls(current.mode, current.highContrast, mist.opacity)
}

@Composable
internal fun StudioMistControls(appearance: StudioMistAppearance, highContrast: Boolean) {
    val save = LocalStudioMistSave.current
    var draft by remember(appearance, highContrast) { mutableStateOf(appearance) }
    val preview = remember(draft, highContrast) {
        studioVisuals(StudioThemeMode.MIST, systemDark = true, highContrast = highContrast, mist = draft)
    }
    val opacityLabel = stringResource(R.string.studio_glass_opacity)
    val depthLabel = stringResource(R.string.studio_glass_depth)

    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.studio_glass_section),
            Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        val controls: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StudioPercentSlider(opacityLabel, draft.opacity, !highContrast,
                    stringResource(R.string.studio_glass_opacity_hint),
                    onChange = { draft = draft.copy(opacity = it) },
                    onCommit = { if (draft != appearance) save(draft) })
                StudioPercentSlider(depthLabel, draft.depth, !highContrast,
                    stringResource(R.string.studio_glass_depth_hint),
                    onChange = { draft = draft.copy(depth = it) },
                    onCommit = { if (draft != appearance) save(draft) })
                TextButton(
                    onClick = {
                        val defaults = StudioMistAppearance()
                        draft = defaults
                        save(defaults)
                    },
                    enabled = !highContrast && (draft.opacity != StudioMistAppearance.DEFAULT_OPACITY ||
                        draft.depth != StudioMistAppearance.DEFAULT_DEPTH),
                ) { Text(stringResource(R.string.studio_glass_reset)) }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 450.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    controls(Modifier.weight(1f))
                    ThemeWindow(preview, maxWidth = 180.dp)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ThemeWindow(preview, maxWidth = 180.dp)
                    controls(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun StudioWallpaperControls(mode: StudioThemeMode, highContrast: Boolean, mistOpacity: Int) {
    val context = LocalContext.current.applicationContext
    val wallpaper = LocalStudioSystemWallpaper.current
    val checked = wallpaper.enabled
    val supported = Build.VERSION.SDK_INT >= 34
    val enabled = supported && !highContrast
    val label = stringResource(R.string.studio_system_wallpaper)
    val hint = when {
        !supported -> stringResource(R.string.studio_system_wallpaper_api)
        highContrast -> stringResource(R.string.studio_system_wallpaper_high_contrast)
        checked && mode == StudioThemeMode.MIST && mistOpacity == 100 ->
            stringResource(R.string.wallpaper_opaque_hint)
        else -> stringResource(R.string.wallpaper_theme_hint)
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .semantics { text = AnnotatedString(label) }
            .toggleable(value = checked, enabled = enabled, role = Role.Switch) {
                wallpaper.copy(enabled = it).save(context, mode)
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, Modifier.weight(1f).clearAndSetSemantics {}, style = MaterialTheme.typography.labelLarge)
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
    Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun StudioWallpaperBrightness(mode: StudioThemeMode, wallpaper: StudioSystemWallpaper) {
    val context = LocalContext.current.applicationContext
    var brightness by remember(mode, wallpaper) { mutableStateOf(wallpaper.brightness) }
    Column(Modifier.fillMaxWidth()) {
        StudioPercentSlider(stringResource(R.string.wallpaper_brightness), brightness, true,
            onChange = { brightness = it },
            onCommit = { wallpaper.copy(brightness = brightness).save(context, mode) })
        TextButton(enabled = brightness != mode.defaultWallpaperBrightness, onClick = {
            brightness = mode.defaultWallpaperBrightness
            wallpaper.copy(brightness = brightness).save(context, mode)
        }) { Text(stringResource(R.string.wallpaper_reset_brightness)) }
    }
}

/** Preview while dragging; commit once when the pointer, keyboard, or accessibility adjustment ends. */
@Composable
internal fun StudioPercentSlider(
    label: String,
    value: Int,
    enabled: Boolean,
    hint: String? = null,
    onChange: (Int) -> Unit,
    onCommit: () -> Unit,
) {
    val typography = MaterialTheme.typography
    Text("$label · $value%", Modifier.clearAndSetSemantics {}, style = typography.labelLarge)
    Slider(
        value = value.toFloat(),
        onValueChange = { onChange(it.roundToInt().coerceIn(0, 100)) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
            // A content description on Material3's merged slider becomes a
            // separate virtual child. Put the name and value on the seek bar.
            text = AnnotatedString(label)
            stateDescription = "$value%"
        },
        enabled = enabled,
        valueRange = 0f..100f,
        onValueChangeFinished = onCommit,
    )
    if (hint != null) Text(hint, style = typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

// Miniature workspace, drawn locally from the same palette. No extra focus targets or screenshots.
@Composable
private fun ThemeWindow(visual: StudioVisuals, maxWidth: Dp = 140.dp) {
    val shape = RoundedCornerShape(10.dp)
    val colors = visual.colors
    val dock = visual.glassPaint(StudioGlassRole.Dock)
    val pane = visual.glassPaint(StudioGlassRole.Reader)
    val editor = visual.glassPaint(StudioGlassRole.Composer)
    Canvas(Modifier.widthIn(max = maxWidth).fillMaxWidth().aspectRatio(1.5f)
        .clip(shape).studioWindowBackground(visual).border(1.dp, colors.outlineVariant, shape)) {
        scale(size.width / 120f, size.height / 80f, pivot = Offset.Zero) {
            fun panel(x: Float, y: Float, w: Float, h: Float, radius: Float, paint: StudioGlassPaint) {
                val topLeft = Offset(x, y)
                val extent = Size(w, h)
                val corner = CornerRadius(radius)
                drawRoundRect(paint.fill, topLeft, extent, corner)
                drawRoundRect(paint.edge, topLeft, extent, corner, style = Stroke(1f))
            }
            fun line(x: Float, y: Float, width: Float, alpha: Float = .28f) {
                drawLine(colors.onSurface.copy(alpha = alpha), Offset(x, y), Offset(x + width, y), 2f, StrokeCap.Round)
            }
            panel(5f, 11f, 18f, 58f, 7f, dock)
            panel(28f, 5f, 87f, 70f, 9f, pane)
            drawRoundRect(colors.onSurface, Offset(8f, 15f), Size(12f, 12f), CornerRadius(4f))
            drawCircle(colors.surface, 2f, Offset(14f, 21f))
            for (y in listOf(33f, 42f, 54f, 62f)) drawCircle(colors.onSurfaceVariant, 2f, Offset(14f, y))
            line(10f, 48f, 8f)
            line(62f, 16f, 43f, .72f)
            line(46f, 25f, 33f)
            line(46f, 31f, 47f, .72f)
            line(46f, 37f, 34f)
            line(46f, 43f, 28f, .72f)
            if (visual.mode == StudioThemeMode.SKETCHBOOK) {
                drawCircle(colors.onSurface, 6f, Offset(94f, 38f), style = Stroke(2f))
                drawLine(colors.onSurface, Offset(98f, 42f), Offset(104f, 48f), 3f, StrokeCap.Round)
            }
            panel(35f, 52f, 73f, 17f, 6f, editor)
            line(49f, 59f, 22f)
            drawCircle(colors.primary, 3f, Offset(101f, 63f))
        }
    }
}
