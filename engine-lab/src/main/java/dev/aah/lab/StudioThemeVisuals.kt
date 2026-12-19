// Kotlin/Material 3 adaptation of Universal Code 95b9e31bbc003a183c135bc708d63c10219ed205:
// web/src/styles.css (workbench materials), web/src/v2/{styles,mist,sketchbook}.css
// (selection, buttons, diff markers, panes), and web/src/lib/appearance.ts (glass defaults).
package dev.aah.lab

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver

// AAH's original palette is retained verbatim, including the system dark variant.
private val LightAccent = Color(0xFF604CE3)

private val StudioLight = lightColorScheme(
    primary = LightAccent,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFEFECFF),
    onPrimaryContainer = Color(0xFF4935B3),
    secondary = Color(0xFF526070),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF1F1F7),
    onSecondaryContainer = Color(0xFF29313C),
    tertiary = Color(0xFF666673),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFE5E8EC),
    onTertiaryContainer = Color(0xFF29313C),
    error = Color(0xFFAB303A),
    onError = Color.White,
    errorContainer = Color(0xFFFDE6E8),
    onErrorContainer = Color(0xFF781E28),
    background = Color(0xFFFAFAFC),
    onBackground = Color(0xFF202027),
    surface = Color.White,
    onSurface = Color(0xFF202027),
    surfaceVariant = Color(0xFFE7EAEE),
    onSurfaceVariant = Color(0xFF666673),
    surfaceTint = Color.Transparent,
    surfaceDim = Color(0xFFE4E7E9),
    surfaceBright = Color.White,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF8F8FB),
    surfaceContainer = Color(0xFFF1F1F7),
    surfaceContainerHigh = Color(0xFFE5E8EC),
    surfaceContainerHighest = Color(0xFFDDE1E6),
    outline = Color(0xFF71717F),
    outlineVariant = Color(0xFFEAEAF0),
    inverseSurface = Color(0xFF292E36),
    inverseOnSurface = Color(0xFFF8F8FB),
    inversePrimary = Color(0xFFD2C9FF),
)

private val StudioDark = darkColorScheme(
    primary = Color(0xFFCAC0FF),
    onPrimary = Color(0xFF2C216F),
    primaryContainer = Color(0xFF433591),
    onPrimaryContainer = Color(0xFFEEE8FF),
    secondary = Color(0xFFBEC8D7),
    onSecondary = Color(0xFF29313C),
    secondaryContainer = Color(0xFF2D3239),
    onSecondaryContainer = Color(0xFFE3E8EE),
    tertiary = Color(0xFFBFC5CE),
    onTertiary = Color(0xFF29313C),
    tertiaryContainer = Color(0xFF2E3238),
    onTertiaryContainer = Color(0xFFE3E8EE),
    error = Color(0xFFFFB1B6),
    onError = Color(0xFF5B1120),
    errorContainer = Color(0xFF7B2330),
    onErrorContainer = Color(0xFFFFE3E5),
    background = Color(0xFF17191B),
    onBackground = Color(0xFFEDEFF2),
    surface = Color(0xFF1D1F22),
    onSurface = Color(0xFFEDEFF2),
    surfaceVariant = Color(0xFF2F3339),
    onSurfaceVariant = Color(0xFFBFC5CE),
    surfaceTint = Color.Transparent,
    surfaceDim = Color(0xFF17191B),
    surfaceBright = Color(0xFF393D43),
    surfaceContainerLowest = Color(0xFF131517),
    surfaceContainerLow = Color(0xFF222428),
    surfaceContainer = Color(0xFF282B30),
    surfaceContainerHigh = Color(0xFF2E3238),
    surfaceContainerHighest = Color(0xFF363B43),
    outline = Color(0xFF9099A6),
    outlineVariant = Color(0xFF3A3F47),
    inverseSurface = Color(0xFFE5E8EC),
    inverseOnSurface = Color(0xFF292E36),
    inversePrimary = LightAccent,
)

// Material's primary doubles as a link/icon color. A white UC button must not
// turn links on a white page white, nor should a pearl segment recolor a list.
@Immutable
internal data class StudioVisuals(
    val mode: StudioThemeMode,
    val isDark: Boolean,
    val colors: ColorScheme,
    val highContrast: Boolean = false,
    val mistBackdropTint: Color = Color.Transparent,
    val action: Color = colors.primary,
    val onAction: Color = colors.onPrimary,
    val actionPressed: Color = colors.onPrimaryContainer,
    val actionBorder: Color = Color.Transparent,
    val dangerAction: Color = colors.error,
    val onDangerAction: Color = colors.onError,
    val success: Color = colors.primary,
    val warning: Color = colors.primary,
    val selection: Color = colors.primaryContainer,
    val onSelection: Color = colors.onPrimaryContainer,
    val selectionBorder: Color = Color.Transparent,
    val track: Color = Color.Transparent,
    val segment: Color = selection,
    val onSegment: Color = onSelection,
    val segmentBorder: Color = selectionBorder,
    val panel: Color = colors.surface,
    val sidebar: Color = colors.surfaceContainerLow,
    val readingPanel: Color = Color.Transparent,
    val composer: Color = colors.surface,
    val composerBorder: Color = colors.outlineVariant,
    val composerFocus: Color = colors.primary,
    val composerMuted: Color = colors.onSurfaceVariant,
    val bubble: Color = selection,
    val bubbleBorder: Color = Color.Transparent,
    val disabledSendBackground: Color = colors.onSurface.copy(alpha = .12f),
    val terminal: Color = Color.Transparent,
    val onTerminal: Color = colors.onSurface,
    val diffAdded: Color = colors.primaryContainer,
    val onDiffAdded: Color = colors.onPrimaryContainer,
    val diffRemoved: Color = colors.errorContainer,
    val onDiffRemoved: Color = colors.onErrorContainer,
)

private val NativeLight = StudioVisuals(StudioThemeMode.NATIVE, false, StudioLight)
private val NativeDark = StudioVisuals(StudioThemeMode.NATIVE, true, StudioDark)

// CSS color-mix(in srgb) for two opaque source colors. Interpolate before
// 8-bit quantization; applying copy(alpha) first rounds the weight itself.
private fun Color.mixWith(base: Color, weight: Float) = Color(
    red = base.red + (red - base.red) * weight,
    green = base.green + (green - base.green) * weight,
    blue = base.blue + (blue - base.blue) * weight,
)

// Opaque Material panes for dialogs, editors and overlays. The translucent
// workbench paints are separate so stacked surfaces never reveal underlying text.
private fun workbenchColors(
    dark: Boolean, window: Color, surface: Color, text: Color, muted: Color,
    accent: Color, onAccent: Color, selected: Color, selectedInk: Color = accent,
    low: Color, control: Color, raised: Color, hover: Color,
    border: Color, strong: Color, danger: Color, dangerStrength: Float = .10f,
): ColorScheme {
    val fixed = Color(0xFFEEEEEE)
    val dim = Color(0xFFDADADA)
    val ink = Color(0xFF202020)
    val subdued = Color(0xFF555555)
    return ColorScheme(
        primary = accent, onPrimary = onAccent,
        primaryContainer = selected, onPrimaryContainer = selectedInk,
        secondary = muted, onSecondary = surface,
        secondaryContainer = control, onSecondaryContainer = text,
        tertiary = accent, onTertiary = onAccent,
        tertiaryContainer = raised, onTertiaryContainer = text,
        error = danger, onError = if (dark) surface else Color.White,
        errorContainer = danger.mixWith(surface, dangerStrength), onErrorContainer = danger,
        background = window, onBackground = text,
        surface = surface, onSurface = text, surfaceTint = Color.Transparent,
        surfaceVariant = raised, onSurfaceVariant = muted,
        surfaceDim = if (dark) window else hover,
        surfaceBright = if (dark) hover else surface,
        surfaceContainerLowest = if (dark) window else surface,
        surfaceContainerLow = low, surfaceContainer = control,
        surfaceContainerHigh = raised, surfaceContainerHighest = hover,
        outline = strong, outlineVariant = border, scrim = Color.Black,
        inverseSurface = text, inverseOnSurface = surface, inversePrimary = surface,
        primaryFixed = fixed, primaryFixedDim = dim, onPrimaryFixed = ink, onPrimaryFixedVariant = subdued,
        secondaryFixed = fixed, secondaryFixedDim = dim, onSecondaryFixed = ink, onSecondaryFixedVariant = subdued,
        tertiaryFixed = fixed, tertiaryFixedDim = dim, onTertiaryFixed = ink, onTertiaryFixedVariant = subdued,
    )
}

// Use the same sRGB mix as the unified diff marker, not the unblended swatch
// (the latter loses text contrast on its own tinted background).
private fun StudioVisuals.diff(added: Color, removed: Color, addWeight: Float, removeWeight: Float) = copy(
    diffAdded = added.mixWith(colors.surface, addWeight),
    onDiffAdded = added.mixWith(colors.onSurface, .72f),
    diffRemoved = removed.mixWith(colors.surface, removeWeight),
    onDiffRemoved = removed.mixWith(colors.onSurface, .72f),
)

private val Light = run {
    val controlHover = Color(0xFFF3F3F3).copy(alpha = .98f)
    val colors = workbenchColors(
        dark = false, window = Color(0xFFF3F3F3), surface = Color.White,
        text = Color(0xFF202020), muted = Color(0xFF616161),
        accent = Color(0xFF303030), onAccent = Color.White, selected = Color(0xFFEEEEEE),
        low = Color(0xFFF9F9F9), control = Color(0xFFF7F7F8), raised = Color(0xFFF3F3F3), hover = Color(0xFFECECEF),
        border = Color.Black.copy(alpha = .14f), strong = Color.Black.copy(alpha = .24f),
        danger = Color(0xFFB42318),
    )
    StudioVisuals(
        StudioThemeMode.LIGHT, false, colors,
        action = Color.White, onAction = colors.primary, actionPressed = Color(0xFFF4F4F4),
        actionBorder = Color.Black.copy(alpha = .32f),
        success = Color(0xFF17663C), warning = Color(0xFF884D0B),
        selection = Color.White, selectionBorder = colors.outline,
        track = colors.onSurface.copy(alpha = .06f),
        panel = Color.White.copy(alpha = .94f), sidebar = colors.surfaceContainerLow.copy(alpha = .94f),
        composer = Color.White.copy(alpha = .98f), bubble = controlHover,
        disabledSendBackground = controlHover,
        terminal = colors.surface,
    ).diff(Color(0xFF1A7F37), Color(0xFFCF222E), .14f, .12f)
}

private val Dark = run {
    val controlHover = Color(0xFF303030).copy(alpha = .98f)
    val colors = workbenchColors(
        dark = true, window = Color(0xFF121212), surface = Color(0xFF1B1B1B),
        text = Color(0xFFF8F8F8), muted = Color(0xFFC3C3C3),
        accent = Color(0xFFF4F4F4), onAccent = Color(0xFF1B1B1B), selected = Color(0xFF303030),
        low = Color(0xFF161616), control = Color(0xFF222222), raised = Color(0xFF303030), hover = Color(0xFF393939),
        border = Color.White.copy(alpha = .20f), strong = Color.White.copy(alpha = .30f),
        danger = Color(0xFFFF9189),
    )
    StudioVisuals(
        StudioThemeMode.DARK, true, colors,
        action = Color.White, onAction = colors.surface, actionPressed = Color(0xFFE9E9E9),
        actionBorder = colors.outlineVariant, dangerAction = Color(0xFFB42318), onDangerAction = Color.White,
        success = Color(0xFF85D5A3), warning = Color(0xFFF2BD72),
        selectionBorder = colors.outlineVariant, track = colors.onSurface.copy(alpha = .06f),
        panel = colors.surfaceContainerLow.copy(alpha = .88f), sidebar = colors.background.copy(alpha = .86f),
        composer = Color(0xFF1A1A1A).copy(alpha = .96f), bubble = controlHover,
        disabledSendBackground = controlHover,
        terminal = Color(0xFF181818), onTerminal = Color(0xFFEDEDED),
    ).diff(Color(0xFF7EE787), Color(0xFFFFA198), .20f, .18f)
}

private val DefaultMist = mistVisuals(StudioMistAppearance.DEFAULT_DEPTH)

private fun mistVisuals(depthPercent: Int): StudioVisuals {
    val depth = depthPercent / 100f
    val control = .03f + .045f * depth
    val accent = Color(0xFFF1F2F5)
    val solid = Color(0xFF24252A)
    val selection = Color(0xFF46474C).copy(alpha = .80f + .04f * depth)
    val colors = workbenchColors(
        dark = true, window = solid, surface = solid,
        text = Color(0xFFF9F9FA), muted = Color(0xFFE8E9ED),
        accent = accent, onAccent = Color(0xFF292B31), selected = selection.compositeOver(solid),
        low = Color(0xFF26272C), control = Color.White.mixWith(solid, control),
        raised = Color.White.mixWith(solid, .025f + control), hover = Color.White.mixWith(solid, .065f + control),
        border = accent.copy(alpha = .10f + .09f * depth), strong = accent.copy(alpha = .18f + .14f * depth),
        danger = Color(0xFFFFB5B3), dangerStrength = .12f,
    )
    return StudioVisuals(
        StudioThemeMode.MIST, true, colors,
        actionPressed = Color.White, actionBorder = Color.White.copy(alpha = .35f),
        dangerAction = Color(0xFFAD3541), onDangerAction = Color.White,
        success = Color(0xFFB5E0C9), warning = Color(0xFFF4D4A5),
        selection = selection, selectionBorder = colors.outlineVariant,
        track = Color(0xFF333439).copy(alpha = .73f + .04f * depth),
        segment = Color(0xFFFAFAFC).copy(alpha = .76f + .08f * depth), onSegment = colors.onPrimary,
        segmentBorder = Color.White.copy(alpha = .34f),
        panel = Color.White.copy(alpha = control), sidebar = Color.Transparent,
        readingPanel = Color(0xFF1E1F22).copy(alpha = .22f),
        // color-mix(in srgb, solid 67%, translucent white card)
        composer = Color(0xFF28292E).copy(alpha = .67f + .33f * control), composerBorder = colors.outline,
        // mist.css scopes --v2-muted to the accent inside the composer.
        composerFocus = accent.copy(alpha = .58f), composerMuted = accent,
        bubble = accent.copy(alpha = .05f + control), bubbleBorder = colors.outlineVariant,
        disabledSendBackground = Color.White.copy(alpha = .065f + control),
        terminal = Color(0xFF1B2027), onTerminal = Color(0xFFEEF5FB),
    ).diff(Color(0xFF7EE787), Color(0xFFFFA198), .12f, .12f)
}

private val Sketchbook = run {
    val ink = Color(0xFF222222)
    val line = Color(0xFF393939)
    val colors = workbenchColors(
        dark = false, window = Color.White, surface = Color.White,
        text = ink, muted = Color(0xFF555555),
        accent = Color(0xFF343434), onAccent = Color.White,
        selected = Color(0xFFE4E4E4), selectedInk = ink,
        low = Color(0xFFF7F7F7), control = Color(0xFFF7F7F7), raised = Color(0xFFEEEEEE), hover = Color(0xFFE4E4E4),
        border = Color(0xFFCDCDCD), strong = Color(0xFF838383), danger = Color(0xFFA23D38),
    )
    StudioVisuals(
        StudioThemeMode.SKETCHBOOK, false, colors,
        action = Color(0xFF232323), actionPressed = Color(0xFF404040), actionBorder = line,
        success = Color(0xFF326747), warning = Color(0xFF884D0B),
        selectionBorder = line, track = ink.copy(alpha = .06f),
        composerBorder = line, composerFocus = ink, bubble = colors.surfaceContainerLow, bubbleBorder = line,
        disabledSendBackground = colors.primaryContainer,
        terminal = colors.surface,
    ).diff(Color(0xFF326747), Color(0xFFA23D38), .14f, .12f)
}

internal fun studioVisuals(
    mode: StudioThemeMode,
    systemDark: Boolean,
    highContrast: Boolean = false,
    mist: StudioMistAppearance = StudioMistAppearance(),
): StudioVisuals {
    val visual = when (mode) {
        StudioThemeMode.NATIVE -> if (systemDark) NativeDark else NativeLight
        StudioThemeMode.LIGHT -> Light
        StudioThemeMode.DARK -> Dark
        StudioThemeMode.MIST -> {
            if (highContrast) DefaultMist
            else {
                val palette = if (mist.depth == StudioMistAppearance.DEFAULT_DEPTH) DefaultMist else mistVisuals(mist.depth)
                palette.copy(mistBackdropTint = Color(0xFF303438).copy(alpha = mist.opacity / 100f))
            }
        }
        StudioThemeMode.SKETCHBOOK -> Sketchbook
    }
    if (!highContrast) return visual
    if (mode == StudioThemeMode.NATIVE) return visual.copy(highContrast = true)
    val solid = visual.colors.surface
    val ink = visual.colors.onSurface
    return visual.copy(
        highContrast = true,
        colors = visual.colors.copy(background = solid, outline = ink, outlineVariant = ink, onSurfaceVariant = ink),
        panel = solid, sidebar = solid, readingPanel = Color.Transparent,
        composer = solid, composerBorder = ink, composerFocus = visual.colors.primary, composerMuted = ink,
        bubble = visual.bubble.compositeOver(solid), bubbleBorder = ink,
        actionBorder = visual.onAction, selection = visual.selection.compositeOver(solid), selectionBorder = ink,
        track = solid, segment = visual.segment.compositeOver(solid), segmentBorder = visual.onSegment,
    )
}
