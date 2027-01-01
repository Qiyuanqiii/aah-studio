package dev.aah.lab

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.unit.dp

/** A window contains the sharp scene. Only the large panes above it sample the frosted copy. */
internal enum class StudioGlassRole(radius: Int, val elevation: Int, val frosted: Boolean = false) {
    Window(28, 12),
    Sidebar(24, 8, true),
    Dock(24, 10, true),
    Toolbar(20, 4, true),
    Reader(24, 0, true),
    Panel(18, 0),
    Control(14, 0),
    Composer(24, 9, true),
    Bubble(20, 0),
    Dialog(24, 14),
    Menu(14, 8);

    val shape = RoundedCornerShape(radius.dp)
    val elevated get() = elevation > 0
}

@Immutable
internal data class StudioGlassPaint(val fill: Color, val edge: Color, val highlight: Color, val reflection: Color)

internal val StudioVisuals.useGlass: Boolean
    get() = !highContrast && mode != StudioThemeMode.SKETCHBOOK

/** Resolve the same glass for the actual workspace, settings samples and contrast tests. */
internal fun StudioVisuals.glassPaint(
    role: StudioGlassRole, tint: Color = Color.Unspecified, border: Color = Color.Unspecified,
    imageAlpha: Float = 0f,
): StudioGlassPaint {
    val sheet = role == StudioGlassRole.Dialog || role == StudioGlassRole.Menu
    if (!useGlass) {
        val paper = when {
            tint.isSpecified -> tint
            role == StudioGlassRole.Bubble -> bubble
            role == StudioGlassRole.Sidebar -> sidebar
            else -> colors.surface
        }
        return StudioGlassPaint(
            paper.compositeOver(colors.surface),
            when {
                highContrast -> colors.onSurface
                border.isSpecified -> border
                else -> composerBorder
            }, Color.Transparent, Color.Transparent,
        )
    }
    val night = isDark
    val base = if (night) Color(0xFF15192C) else Color(0xFFF7FAFF)
    val accent = if (night) Color(0xFFDFE6FF) else Color(0xFFBCCEF9)
    val fill = when {
        tint.isSpecified -> tint
        sheet -> if (night) Color(0xFF191C2C) else Color(0xFFF3F6FF)
        role == StudioGlassRole.Window -> base.copy(alpha = .18f)
        role == StudioGlassRole.Reader -> base.copy(alpha = if (night) .73f else .84f)
        role == StudioGlassRole.Sidebar -> base.copy(alpha = if (night) .71f else .79f)
        role == StudioGlassRole.Toolbar -> base.copy(alpha = if (night) .72f else .78f)
        role == StudioGlassRole.Dock -> base.copy(alpha = if (night) .70f else .75f)
        role == StudioGlassRole.Composer -> {
            if (mode == StudioThemeMode.MIST) composer
            else base.copy(alpha = if (night) .72f else .77f)
        }
        role == StudioGlassRole.Bubble -> if (night) accent.copy(alpha = .12f) else Color.White.copy(alpha = .72f)
        role == StudioGlassRole.Control -> if (night) accent.copy(alpha = .09f) else Color.White.copy(alpha = .64f)
        else -> if (night) accent.copy(alpha = .075f) else Color.White.copy(alpha = .55f)
    }
    val glassDepth = if (mode == StudioThemeMode.MIST) colors.outline.alpha else .22f
    val edge = when {
        border.isSpecified -> border
        night -> Color(0xFFF4F6FF).copy(alpha = if (role.elevated) glassDepth else glassDepth * .7f)
        role.elevated || role.frosted -> Color.White.copy(alpha = .80f)
        else -> Color(0xFF314F83).copy(alpha = .16f)
    }
    val small = !role.elevated && !role.frosted
    val highlight = Color.White.copy(alpha = when {
        night && small -> .025f
        night -> .06f
        small -> .13f
        else -> .30f
    })
    val reflection = when {
        small || role == StudioGlassRole.Window -> Color.Transparent
        night -> Color(0xFFFFBEA8).copy(alpha = .072f)
        else -> Color(0xFFA5B9F7).copy(alpha = .17f)
    }
    // Leave uncovered wallpaper untouched. Limit its contribution only behind small lettering,
    // including white photos on a dark desk and black photos on a light one.
    val protected = when {
        sheet -> fill.compositeOver(colors.surface)
        role.frosted -> {
            val shield = studioPhotoBackingAlpha(imageAlpha, if (night) .40f else .17f)
            if (shield == 0f) fill else fill.compositeOver(
                (if (night) Color(0xFF0C1124) else Color.White).copy(alpha = shield),
            )
        }
        else -> fill
    }
    return StudioGlassPaint(protected, edge, highlight, reflection)
}

@Composable
internal fun Modifier.studioGlass(
    role: StudioGlassRole,
    shape: Shape = role.shape,
    tint: Color = Color.Unspecified,
    border: Color = Color.Unspecified,
    elevated: Boolean = role.elevated,
    clip: Boolean = true,
    visual: StudioVisuals = LocalStudioVisuals.current,
): Modifier {
    // Only user-selected images can have arbitrary luminance. The built-in scenes use
    // their own light and dark palettes, so keep their colours visible through the frost.
    val exposure = if (LocalStudioSystemWallpaperVisible.current) {
        LocalStudioSystemWallpaper.current.brightness / 100f
    } else LocalStudioPhoto.current?.effects?.alpha(visual.isDark) ?: 0f
    val paint = visual.glassPaint(role, tint, border, exposure)
    val glass = visual.useGlass
    val framed = when {
        elevated && glass -> shadow(
            role.elevation.coerceAtLeast(3).dp, shape, clip,
            ambientColor = Color(0xFF182C57), spotColor = Color(0xFF030F32),
        )
        clip -> clip(shape)
        else -> this
    }
    if (!glass) return framed.background(paint.fill, shape).border(1.dp, paint.edge, shape)
    val layer = if (clip && role.frosted) framed.studioFrost() else framed
    val face = layer.drawWithCache {
        if (size.isEmpty()) return@drawWithCache onDrawBehind {}
        val outline = shape.createOutline(size, layoutDirection, this)
        val shine = Brush.linearGradient(
            0f to paint.highlight.compositeOver(paint.fill),
            .36f to paint.fill,
            1f to paint.fill,
            end = Offset(size.width * .4f, size.height),
        )
        val glow = if (paint.reflection.alpha == 0f) null else Brush.radialGradient(
            listOf(paint.reflection, paint.reflection.copy(alpha = 0f)),
            center = Offset(size.width * .91f, size.height * .29f),
            radius = size.maxDimension * .63f,
        )
        onDrawBehind {
            drawOutline(outline, shine)
            if (glow != null) drawOutline(outline, glow)
        }
    }
    if (border.isSpecified || !role.elevated && !role.frosted) return face.border(1.dp, paint.edge, shape)
    val top = Color.White.copy(alpha = if (visual.isDark) .19f else .62f).compositeOver(paint.edge)
    val bottom = if (visual.isDark) paint.edge else Color(0xFF546F9D).copy(alpha = .24f)
    return face.border(1.dp, Brush.verticalGradient(0f to top, .4f to paint.edge, 1f to bottom), shape)
}
