package dev.aah.lab

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val TransparencyKey = "photo-transparency"
private const val BlurKey = "photo-blur"

internal data class StudioPhotoEffects(val transparency: Int? = null, val blur: Int = 0) {
    init {
        require((transparency == null || transparency in 0..100) && blur in 0..100)
    }

    // Until explicitly adjusted, keep the original theme-specific photo strengths.
    fun transparencyPercent(dark: Boolean) = transparency ?: if (dark) 73 else 76
    fun alpha(dark: Boolean) = (100 - transparencyPercent(dark)) / 100f

    fun save(context: Context) {
        val edit = context.getSharedPreferences("studio-theme", Context.MODE_PRIVATE).edit()
        if (transparency == null) edit.remove(TransparencyKey) else edit.putInt(TransparencyKey, transparency)
        edit.putInt(BlurKey, blur).apply()
    }

    companion object {
        fun fromPreferences(values: Map<String, *>) = StudioPhotoEffects(
            (values[TransparencyKey] as? Int)?.coerceIn(0, 100),
            (values[BlurKey] as? Int)?.coerceIn(0, 100) ?: 0,
        )
    }
}

internal data class StudioPhotoFrame(
    val image: ImageBitmap, val effects: StudioPhotoEffects, val crop: StudioPhotoCrop,
)

internal val LocalStudioSystemWallpaperVisible = compositionLocalOf { false }
internal val LocalStudioPhoto = compositionLocalOf<StudioPhotoFrame?> { null }

// Keep more of the photo visible in open areas than behind small labels and messages.
internal fun studioPhotoBackingAlpha(photoAlpha: Float, maxPhotoAlpha: Float): Float =
    if (photoAlpha <= maxPhotoAlpha) 0f else 1f - maxPhotoAlpha / photoAlpha

@Composable
internal fun Modifier.studioPhotoBacking(
    horizontal: Dp = 0.dp, vertical: Dp = 0.dp, maxPhotoAlpha: Float = .20f,
): Modifier {
    val visual = LocalStudioVisuals.current
    val alpha = if (LocalStudioSystemWallpaperVisible.current) {
        systemWallpaperBacking(visual.mode, LocalStudioSystemWallpaper.current.brightness)
    } else {
        val photo = LocalStudioPhoto.current ?: return this
        studioPhotoBackingAlpha(photo.effects.alpha(visual.isDark), maxPhotoAlpha)
    }
    if (alpha == 0f) return this
    val color = visual.colors.background.copy(alpha = alpha)
    val shape = if (horizontal == 0.dp) RectangleShape else MaterialTheme.shapes.medium
    return background(color, shape).padding(horizontal = horizontal, vertical = vertical)
}

/** Only the bitmap gets a blur layer. Controls, text, popups and system wallpaper stay untouched. */
@Composable
internal fun BoxScope.StudioPhotoBackground(frame: StudioPhotoFrame?) {
    if (frame == null) return
    val visual = LocalStudioVisuals.current
    val alpha = frame.effects.alpha(visual.isDark)
    val blur = frame.effects.blur
    BoxWithConstraints(Modifier.matchParentSize().clipToBounds().background(visual.colors.background)) {
        if (alpha == 0f) return@BoxWithConstraints
        val nativeBlur = blur != 0 && Build.VERSION.SDK_INT >= 31
        val image = if (blur != 0 && !nativeBlur) legacyBlurredPhoto(frame.image, blur) else frame.image
        val layer = if (nativeBlur) Modifier.blur(minOf(maxWidth, maxHeight) * (blur * .0005f)) else Modifier
        Canvas(Modifier.fillMaxSize().then(layer)) {
            drawPhotoBackground(frame, image, alpha)
        }
    }
}

internal fun DrawScope.drawPhotoBackground(frame: StudioPhotoFrame, image: ImageBitmap, alpha: Float) {
    // Rounding the Android 11 blur copy to whole pixels must not change the crop.
    drawStudioPhoto(image, frame.crop, Rect(Offset.Zero, size), alpha,
        imageAspect = frame.image.width.toFloat() / frame.image.height)
}

// Android 11 has no RenderEffect. Limit the working copy to 512px and keep all work off the UI thread.
@Composable
private fun legacyBlurredPhoto(source: ImageBitmap, blur: Int): ImageBitmap {
    val context = LocalContext.current.applicationContext
    var result by remember(source) { mutableStateOf(source) }
    LaunchedEffect(source, blur) {
        result = withContext(Dispatchers.Default) { blurAndroid11(context, source.asAndroidBitmap(), blur) }
    }
    return result
}

@Suppress("DEPRECATION")
private fun blurAndroid11(context: Context, source: Bitmap, percent: Int): ImageBitmap {
    val scale = minOf(1f, 512f / maxOf(source.width, source.height))
    val width = (source.width * scale).roundToInt().coerceAtLeast(1)
    val height = (source.height * scale).roundToInt().coerceAtLeast(1)
    val bitmap = Bitmap.createScaledBitmap(source, width, height, true)
    return try {
        blurWithRenderScript(context, bitmap, percent)
    } catch (_: android.renderscript.RSRuntimeException) {
        // Some Android 11 drivers reject the blur intrinsic. Preserve the photo in that case.
        bitmap.asImageBitmap()
    }
}

@Suppress("DEPRECATION")
private fun blurWithRenderScript(context: Context, bitmap: Bitmap, percent: Int): ImageBitmap {
    val width = bitmap.width
    val height = bitmap.height
    val rs = android.renderscript.RenderScript.create(context)
    try {
        val input = android.renderscript.Allocation.createFromBitmap(rs, bitmap)
        val output = android.renderscript.Allocation.createTyped(rs, input.type)
        val filter = android.renderscript.ScriptIntrinsicBlur.create(rs, android.renderscript.Element.U8_4(rs))
        try {
            filter.setRadius((minOf(width, height) * percent * .0005f).coerceIn(.1f, 25f))
            filter.setInput(input)
            filter.forEach(output)
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { output.copyTo(it) }.asImageBitmap()
        } finally {
            filter.destroy()
            output.destroy()
            input.destroy()
        }
    } finally {
        rs.destroy()
    }
}
