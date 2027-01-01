package dev.aah.lab

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalTextApi::class)
private val StudioFont = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { weight ->
        Font(
            R.font.studio_oppo_sans,
            weight = weight,
            variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)),
        )
    }
)

private fun studioText(
    size: Int,
    lineHeight: Int,
    weight: FontWeight = FontWeight.Normal,
    letterSpacing: Double = 0.0,
) = TextStyle(
    fontFamily = StudioFont,
    fontWeight = weight,
    fontSynthesis = FontSynthesis.None,
    fontSize = size.sp,
    lineHeight = lineHeight.sp,
    letterSpacing = letterSpacing.sp,
)

private val StudioTypography = Typography(
    displayLarge = studioText(50, 58, FontWeight.Bold, -1.5),
    displayMedium = studioText(42, 50, FontWeight.Bold, -1.1),
    displaySmall = studioText(36, 44, FontWeight.Bold, -0.8),
    headlineLarge = studioText(32, 40, FontWeight.Bold, -0.5),
    headlineMedium = studioText(28, 36, FontWeight.SemiBold, -0.4),
    headlineSmall = studioText(24, 32, FontWeight.SemiBold, -0.25),
    titleLarge = studioText(21, 29, FontWeight.SemiBold),
    titleMedium = studioText(16, 24, FontWeight.SemiBold),
    titleSmall = studioText(14, 22, FontWeight.SemiBold),
    bodyLarge = studioText(16, 25),
    bodyMedium = studioText(14, 22),
    bodySmall = studioText(12, 19),
    labelLarge = studioText(14, 20, FontWeight.Medium),
    labelMedium = studioText(12, 18, FontWeight.Medium),
    labelSmall = studioText(11, 16, FontWeight.Medium, 0.15),
)

private val StudioShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp),
)

// Adapted from web/src/v2/sketchbook.css: retain the reading and editing font;
// only the headings and brand use the available serif fallback.
private val SketchTypography = StudioTypography.copy(
    headlineLarge = StudioTypography.headlineLarge.copy(fontFamily = FontFamily.Serif),
    headlineMedium = StudioTypography.headlineMedium.copy(fontFamily = FontFamily.Serif),
    headlineSmall = StudioTypography.headlineSmall.copy(fontFamily = FontFamily.Serif),
    titleLarge = StudioTypography.titleLarge.copy(fontFamily = FontFamily.Serif),
    titleMedium = StudioTypography.titleMedium.copy(fontFamily = FontFamily.Serif),
)

private val WorkbenchShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(10.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

private val SketchShapes = WorkbenchShapes.copy(
    medium = RoundedCornerShape(8.dp),
    large = RoundedCornerShape(8.dp, 10.dp, 7.dp, 11.dp),
    extraLarge = RoundedCornerShape(8.dp),
)

internal val LocalStudioVisuals = staticCompositionLocalOf { studioVisuals(StudioThemeMode.NATIVE, false) }
internal val LocalStudioThemeSelect = staticCompositionLocalOf<(StudioThemeMode) -> Unit> {
    error("Theme selection requires StudioTheme")
}

internal val LocalStudioLandscape = compositionLocalOf { true }
internal val LocalStudioSystemWallpaper = compositionLocalOf { StudioSystemWallpaper(false, 65) }
internal val LocalStudioMistAppearance = compositionLocalOf { StudioMistAppearance() }
internal val LocalStudioMistSave = staticCompositionLocalOf<(StudioMistAppearance) -> Unit> {
    error("Glass controls require StudioTheme")
}

@Composable
internal fun StudioTheme(wallpaperShowing: Boolean = false, content: @Composable () -> Unit) {
    val context = LocalContext.current.applicationContext
    val mode = rememberStudioThemeMode(context)
    val systemDark = isSystemInDarkTheme()
    val highContrast = studioHighContrast(context)
    val mist = rememberStudioMistAppearance(context)
    val appliedMist = mist.takeIf { mode == StudioThemeMode.MIST && !highContrast } ?: StudioMistAppearance()
    val wallpaper = rememberStudioSystemWallpaper(context, mode)
    val wallpaperPalette = wallpaperShowing && mode == StudioThemeMode.MIST && !highContrast &&
        wallpaper.enabled && mist.opacity < 100
    val visual = remember(mode, systemDark, highContrast, appliedMist, wallpaperPalette, wallpaper.brightness) {
        studioVisuals(mode, systemDark, highContrast, appliedMist).let {
            if (wallpaperPalette) studioWallpaperVisuals(it, wallpaper.brightness) else it
        }
    }
    val select = remember(context) { { chosen: StudioThemeMode -> saveStudioTheme(context, chosen) } }
    val saveMist = remember(context) { { chosen: StudioMistAppearance -> saveStudioMistAppearance(context, chosen) } }
    val sketch = mode == StudioThemeMode.SKETCHBOOK && !highContrast
    CompositionLocalProvider(
        LocalStudioVisuals provides visual,
        LocalStudioThemeSelect provides select,
        LocalStudioSystemWallpaper provides wallpaper,
        LocalStudioLandscape provides rememberStudioLandscape(context),
        LocalStudioMistAppearance provides mist,
        LocalStudioMistSave provides saveMist,
    ) {
        MaterialTheme(
            colorScheme = visual.colors,
            typography = if (sketch) SketchTypography else StudioTypography,
            shapes = when {
                mode == StudioThemeMode.NATIVE -> StudioShapes
                sketch -> SketchShapes
                else -> WorkbenchShapes
            },
            content = { StudioUiLanguageHost(content) },
        )
    }
}

// Keep the wallpaper contribution under Mist text at the original 7% as brightness rises.
internal fun systemWallpaperBacking(mode: StudioThemeMode, brightness: Int): Float {
    if (mode != StudioThemeMode.MIST) return .94f
    val baseline = mode.defaultWallpaperBrightness
    return if (brightness <= baseline) 0f else 1f - baseline.toFloat() / brightness
}

/** Keep readable overlays dark even over white wallpaper and linear-light blending. */
internal fun studioWallpaperVisuals(
    visual: StudioVisuals, brightness: Int = StudioThemeMode.MIST.defaultWallpaperBrightness,
): StudioVisuals {
    val darkCover = Color(0xFF24262B)
    val backing = systemWallpaperBacking(visual.mode, brightness)
    return visual.copy(
        colors = visual.colors.copy(error = Color(0xFFFFD0CE)),
        panel = darkCover.copy(alpha = maxOf(.25f, backing)),
        sidebar = darkCover.copy(alpha = backing),
        composer = visual.composer.copy(alpha = maxOf(visual.composer.alpha, backing)),
        bubble = darkCover.copy(alpha = maxOf(.55f, backing)),
        disabledSendBackground = darkCover.copy(alpha = .45f),
    )
}

@Composable
internal fun StudioFontLicense(onDismiss: () -> Unit) {
    val resources = LocalContext.current.resources
    val license = remember(resources) {
        resources.openRawResource(R.raw.studio_oppo_sans_license).bufferedReader().use { it.readText() }
    }
    ToolDialogFrame("OPPO Sans 4.0 字体许可", StudioSymbol.Palette, onDismiss) {
        SelectionContainer {
            Text(license, Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                style = MaterialTheme.typography.bodyMedium)
        }
    }
}
