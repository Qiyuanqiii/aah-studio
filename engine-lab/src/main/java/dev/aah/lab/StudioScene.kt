package dev.aah.lab

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Never sample a window or any UI. Only app-owned wallpaper pixels are available to the panes. */
private class StudioFrost(
    val image: ImageBitmap,
    val imageAspect: Float,
    val crop: StudioPhotoCrop,
    val alpha: Float,
    val base: Color,
) {
    var frame by mutableStateOf(Rect.Zero)
}

private val LocalStudioFrost = compositionLocalOf<StudioFrost?> { null }

internal fun StudioVisuals.showLandscape(enabled: Boolean, hasPhoto: Boolean, systemWallpaper: Boolean): Boolean =
    enabled && useGlass && !hasPhoto && !systemWallpaper && mistBackdropTint.alpha < 1f

@Composable
private fun rememberLandscape(dark: Boolean): ImageBitmap? {
    val resources = LocalContext.current.applicationContext.resources
    val id = if (dark) R.drawable.studio_night else R.drawable.studio_dawn
    return key(id) {
        produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.IO) { BitmapFactory.decodeResource(resources, id)?.asImageBitmap() }
        }.value
    }
}

// Downsample progressively so thin stars and hard edges do not alias into the translucent panes.
// The final filtered map is shared by every pane. Panning and resizing only change its transform.
private fun frostedMap(image: ImageBitmap): ImageBitmap {
    val source = image.asAndroidBitmap()
    val length = maxOf(source.width, source.height)
    var bitmap = source
    var limit = minOf(length, 256)
    while (true) {
        val scale = limit.toFloat() / length
        bitmap = Bitmap.createScaledBitmap(bitmap, (source.width * scale).roundToInt().coerceAtLeast(1),
            (source.height * scale).roundToInt().coerceAtLeast(1), true)
        if (limit <= 32) return bitmap.asImageBitmap()
        limit /= 2
    }
}

@Composable
private fun rememberFrost(
    image: ImageBitmap?, crop: StudioPhotoCrop, alpha: Float, base: Color,
): StudioFrost? {
    if (image == null || alpha == 0f) return null
    // A switched (or removed) private photo must never retain the previous map for a frame.
    val blurred = key(image) {
        produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.Default) { frostedMap(image) }
        }.value
    } ?: return null
    // Rounding the small map to whole pixels changes its aspect ratio, especially for panoramas.
    return remember(image, blurred, crop, alpha, base) {
        StudioFrost(blurred, image.width.toFloat() / image.height, crop, alpha, base)
    }
}

/** Preserve one foreground composition while wallpaper, layout, theme and window visibility change. */
@Composable
internal fun BoxScope.StudioSceneContent(showArt: Boolean = false, content: @Composable () -> Unit) {
    val visual = LocalStudioVisuals.current
    val photo = LocalStudioPhoto.current
    val enabled = LocalStudioLandscape.current && showArt
    val art = if (visual.showLandscape(enabled, photo != null, LocalStudioSystemWallpaperVisible.current)) {
        rememberLandscape(visual.isDark)
    } else null
    val crop = photo?.crop ?: StudioPhotoCrop(x = .50f, y = .31f)
    val alpha = photo?.effects?.alpha(visual.isDark) ?: (1f - visual.mistBackdropTint.alpha)
    val base = if (photo == null && visual.mode == StudioThemeMode.MIST) visual.mistBackdropTint.copy(alpha = 1f)
        else visual.colors.background
    // An explicitly blurred photograph already has a filtered layer underneath every pane.
    val source = if (photo == null) art else photo.image.takeIf { photo.effects.blur == 0 && visual.useGlass }
    val frost = rememberFrost(source, crop, alpha, base)
    if (photo != null) {
        StudioPhotoBackground(photo)
    } else if (art != null) {
        val ink = if (visual.isDark) Color(0xFF0C1124) else Color(0xFFF2F6FF)
        val veil = remember(ink) {
            Brush.verticalGradient(
                0f to ink.copy(alpha = .77f), .18f to ink.copy(alpha = .03f),
                .36f to ink.copy(alpha = .07f), .63f to ink.copy(alpha = .48f), 1f to ink.copy(alpha = .66f),
            )
        }
        Canvas(Modifier.matchParentSize().clipToBounds()) {
            drawRect(base)
            drawStudioPhoto(art, crop, Rect(Offset.Zero, size))
            drawRect(veil)
            if (visual.mistBackdropTint.alpha > 0f) drawRect(visual.mistBackdropTint)
        }
    }
    if (frost != null) {
        Box(Modifier.matchParentSize().onGloballyPositioned {
            frost.frame = Rect(it.positionInRoot(), it.size.toSize())
        })
    }
    CompositionLocalProvider(
        LocalStudioFrost provides if (photo != null || art != null) frost else LocalStudioFrost.current,
        content = content,
    )
}

@Composable
internal fun Modifier.studioFrost(): Modifier {
    val frost = LocalStudioFrost.current ?: return this
    var origin by remember { mutableStateOf(Offset.Zero) }
    return onGloballyPositioned { origin = it.positionInRoot() }.drawBehind {
        val frame = frost.frame.translate(-origin)
        if (!frame.isEmpty) {
            drawRect(frost.base)
            drawStudioPhoto(frost.image, frost.crop, frame, frost.alpha, frost.imageAspect)
        }
    }
}
