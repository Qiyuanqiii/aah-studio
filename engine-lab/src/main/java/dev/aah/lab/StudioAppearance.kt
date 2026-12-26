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
import androidx.compose.ui.platform.LocalConfiguration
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
    StudioWallpaperControls(current.mode, current.highContrast, mist.opacity)
    if (current.mode == StudioThemeMode.MIST) StudioMistControls(mist, current.highContrast)
}

@Composable
private fun StudioMistControls(appearance: StudioMistAppearance, highContrast: Boolean) {
    val save = LocalStudioMistSave.current
    val chinese = LocalConfiguration.current.locales[0]?.language == "zh"
    val colors = MaterialTheme.colorScheme
    var draft by remember(appearance, highContrast) { mutableStateOf(appearance) }
    val preview = remember(draft, highContrast) {
        studioVisuals(StudioThemeMode.MIST, systemDark = true, highContrast = highContrast, mist = draft)
    }
    val opacityLabel = if (chinese) "玻璃不透明度" else "Glass opacity"
    val depthLabel = if (chinese) "玻璃深度" else "Glass depth"

    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (chinese) "雾透调节" else "Frosted glass",
            Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        if (highContrast) {
            Text(if (chinese) "系统高对比度已开启；暂用实底，保留你的雾透设置。"
                else "System high contrast uses a solid background. Your glass settings are kept.",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        val controls: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StudioPercentSlider(opacityLabel, draft.opacity, !highContrast,
                    if (chinese) "值越高，应用底图上的灰色覆盖越强。"
                    else "Higher opacity adds more gray tint over the app backdrop.",
                    onChange = { draft = draft.copy(opacity = it) },
                    onCommit = { if (draft != appearance) save(draft) })
                StudioPercentSlider(depthLabel, draft.depth, !highContrast,
                    if (chinese) "只改变边框和控件的层次，不改变底图。"
                    else "Changes the contrast of borders and controls, not the backdrop.",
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
                ) { Text(if (chinese) "恢复雾透默认值" else "Reset glass settings") }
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
    val chinese = LocalConfiguration.current.locales[0]?.language == "zh"
    val supported = Build.VERSION.SDK_INT >= 34
    val enabled = supported && !highContrast
    val label = if (chinese) "使用系统壁纸" else "Use system wallpaper"
    val hint = when {
        !supported -> if (chinese) "需要 Android 14 或更新版本。" else "Requires Android 14 or later."
        highContrast -> if (chinese) "系统高对比度开启时不会使用壁纸。" else "Unavailable while system high contrast is on."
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
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (checked && enabled) {
            var brightness by remember(mode, wallpaper) { mutableStateOf(wallpaper.brightness) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    StudioPercentSlider(stringResource(R.string.wallpaper_brightness), brightness, true,
                        onChange = { brightness = it },
                        onCommit = { wallpaper.copy(brightness = brightness).save(context, mode) })
                }
                TextButton(enabled = brightness != mode.defaultWallpaperBrightness, onClick = {
                    brightness = mode.defaultWallpaperBrightness
                    wallpaper.copy(brightness = brightness).save(context, mode)
                }) { Text(stringResource(R.string.wallpaper_reset_brightness)) }
            }
        }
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
    Canvas(Modifier.widthIn(max = maxWidth).fillMaxWidth().aspectRatio(1.5f)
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
