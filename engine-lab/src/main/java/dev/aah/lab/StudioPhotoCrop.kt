package dev.aah.lab

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.isFinite
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform

internal const val MaxPhotoZoom = 4f

/** Focus and visible bounds are fractions of the original image, independent of display density. */
internal data class StudioPhotoCrop(val x: Float = .5f, val y: Float = .5f, val zoom: Float = 1f) {
    init {
        require(x in 0f..1f && y in 0f..1f && zoom in 1f..MaxPhotoZoom)
    }

    fun bounds(imageAspect: Float, frameAspect: Float): Rect {
        val halfWidth = .5f * minOf(1f, frameAspect / imageAspect) / zoom
        val halfHeight = .5f * minOf(1f, imageAspect / frameAspect) / zoom
        val cx = x.coerceIn(halfWidth, 1f - halfWidth)
        val cy = y.coerceIn(halfHeight, 1f - halfHeight)
        return Rect(cx - halfWidth, cy - halfHeight, cx + halfWidth, cy + halfHeight)
    }

    // Keep the image point under the fingers fixed while zooming, then apply the drag.
    fun transform(imageAspect: Float, frame: Rect, centroid: Offset, pan: Offset, factor: Float): StudioPhotoCrop {
        if (frame.isEmpty || !factor.isFinite() || !centroid.isFinite || !pan.isFinite) return this
        val visible = bounds(imageAspect, frame.width / frame.height)
        val next = (zoom * factor).coerceIn(1f, MaxPhotoZoom)
        val ratio = zoom / next
        fun move(center: Float, span: Float, anchor: Float, delta: Float, length: Float): Float {
            val half = (span * ratio * .5f).coerceAtMost(.5f)
            val shift = (anchor * (1f - ratio) - delta * ratio) * span / length
            return (center + shift).coerceIn(half, 1f - half)
        }
        val offset = centroid - frame.center
        return StudioPhotoCrop(
            move(visible.center.x, visible.width, offset.x, pan.x, frame.width),
            move(visible.center.y, visible.height, offset.y, pan.y, frame.height),
            next,
        )
    }
}

internal data class StudioPhotoCrops(
    val landscape: StudioPhotoCrop = StudioPhotoCrop(),
    val portrait: StudioPhotoCrop = StudioPhotoCrop(),
) {
    fun get(wide: Boolean) = if (wide) landscape else portrait
    fun change(wide: Boolean, crop: StudioPhotoCrop) =
        if (wide) copy(landscape = crop) else copy(portrait = crop)

    fun save(context: Context) {
        val edit = context.getSharedPreferences("studio-theme", Context.MODE_PRIVATE).edit()
        fun write(key: String, crop: StudioPhotoCrop) {
            if (crop == StudioPhotoCrop()) edit.remove(key)
            else edit.putString(key, "${crop.x},${crop.y},${crop.zoom}")
        }
        write(LandscapeKey, landscape)
        write(PortraitKey, portrait)
        edit.apply()
    }

    companion object {
        private const val LandscapeKey = "photo-crop-landscape"
        private const val PortraitKey = "photo-crop-portrait"

        fun fromPreferences(values: Map<String, *>): StudioPhotoCrops {
            fun read(key: String): StudioPhotoCrop {
                val parts = (values[key] as? String)?.split(',', limit = 4)
                if (parts?.size != 3) return StudioPhotoCrop()
                val (x, y, zoom) = parts.map { it.toFloatOrNull() ?: return StudioPhotoCrop() }
                if (x !in 0f..1f || y !in 0f..1f || zoom !in 1f..MaxPhotoZoom) return StudioPhotoCrop()
                return StudioPhotoCrop(x, y, zoom)
            }
            return StudioPhotoCrops(read(LandscapeKey), read(PortraitKey))
        }
    }
}

// The editor, settings thumbnail and full workspace use the same transform without re-encoding.
internal fun DrawScope.drawStudioPhoto(
    image: ImageBitmap, crop: StudioPhotoCrop, frame: Rect, alpha: Float = 1f,
    imageAspect: Float = image.width.toFloat() / image.height,
) {
    if (frame.isEmpty) return
    val bounds = crop.bounds(imageAspect, frame.width / frame.height)
    val width = frame.width / bounds.width
    val height = frame.height / bounds.height
    withTransform({
        translate(frame.left - bounds.left * width, frame.top - bounds.top * height)
        scale(width / image.width, height / image.height, Offset.Zero)
    }) { drawImage(image, alpha = alpha) }
}
