package dev.aah.lab

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.DrawStyle
import org.junit.Assert.*
import org.junit.Test

class StudioPhotoCropTest {
    private val frame = Rect(20f, 15f, 820f, 415f)
    private val original = StudioPhotoCrop()
    private val epsilon = .00001f

    @Test fun defaultMatchesCenteredCoverForLandscapePortraitAndSquare() {
        assertEquals(Rect(0f, .25f, 1f, .75f), original.bounds(1f, 2f))
        assertEquals(Rect(.25f, 0f, .75f, 1f), original.bounds(2f, 1f))
        assertEquals(Rect(0f, 0f, 1f, 1f), original.bounds(1f, 1f))
    }

    private class Photo(override val width: Int, override val height: Int) : ImageBitmap {
        override val config = ImageBitmapConfig.Argb8888
        override val colorSpace = ColorSpaces.Srgb
        override val hasAlpha = false
        override fun prepareToDraw() = Unit
        override fun readPixels(buffer: IntArray, startX: Int, startY: Int, width: Int, height: Int,
            bufferOffset: Int, stride: Int) = error("Only the image dimensions are needed")
    }

    @Test fun roundedBlurCopyDrawsTheSameRightEdgeCropAsTheOriginal() {
        val photo = StudioPhotoFrame(Photo(2048, 170), StudioPhotoEffects(blur = 20), StudioPhotoCrop(x = 1f, zoom = 4f))
        val blurred = Photo(512, 43)
        val matrix = Matrix()
        var drawn: ImageBitmap? = null
        val scope = object : DrawScope by CanvasDrawScope() {
            override fun drawImage(image: ImageBitmap, topLeft: Offset, alpha: Float, style: DrawStyle,
                colorFilter: ColorFilter?, blendMode: BlendMode) { drawn = image }
        }
        val context = scope.drawContext
        context.size = Size(1920f, 960f)
        context.canvas = object : Canvas by context.canvas {
            override fun save() = Unit
            override fun restore() = Unit
            override fun translate(dx: Float, dy: Float) = matrix.translate(dx, dy)
            override fun scale(sx: Float, sy: Float) = matrix.scale(sx, sy)
        }
        scope.drawPhotoBackground(photo, blurred, 1f)
        assertSame(blurred, drawn)
        // The rightmost 85 original pixels fill the frame, even after rounding 42.5 to 43.
        assertEquals(0f, matrix.map(Offset(1963f / 4, 0f)).x, .01f)
        assertEquals(1920f, matrix.map(Offset(512f, 0f)).x, .01f)
        assertEquals(480f, matrix.map(Offset(0f, 21.5f)).y, .01f)
    }

    @Test fun draggingFollowsThePhotoAndReversesImmediatelyAtAnEdge() {
        val bottom = original.transform(1f, frame, frame.center, Offset(1000f, -3000f), 1f)
        assertEquals(Rect(0f, .5f, 1f, 1f), bottom.bounds(1f, 2f))
        val next = bottom.transform(1f, frame, frame.center, Offset(0f, 80f), 1f)
        assertEquals(.65f, next.y, epsilon)
        assertEquals(.5f, next.x, epsilon)
    }

    @Test fun pinchKeepsTheSamePointUnderMovingFingers() {
        val finger = Offset(580f, 135f)
        val delta = Offset(25f, -40f)
        val scaled = original.transform(1f, frame, finger, delta, 2f)
        fun point(crop: StudioPhotoCrop, anchor: Offset): Offset {
            val region = crop.bounds(1f, 2f)
            return region.topLeft + Offset(
                region.width * (anchor.x - frame.left) / frame.width,
                region.height * (anchor.y - frame.top) / frame.height,
            )
        }
        val before = point(original, finger)
        val after = point(scaled, finger + delta)
        assertEquals(before.x, after.x, epsilon)
        assertEquals(before.y, after.y, epsilon)
        assertEquals(2f, scaled.zoom, 0f)
        assertEquals(MaxPhotoZoom, scaled.transform(1f, frame, finger, delta, 50f).zoom, 0f)
        assertEquals(1f, scaled.transform(1f, frame, finger, delta, .001f).zoom, 0f)
        assertEquals(scaled, scaled.transform(1f, frame, finger, delta, Float.NaN))
        assertEquals(scaled, scaled.transform(1f, Rect.Zero, finger, delta, 1f))
    }

    @Test fun allEdgesStayCoveredAfterRotationOrResize() {
        for (photo in listOf(.1f, .5625f, 1f, 1.8f, 12f)) {
            for (ratio in listOf(.45f, .625f, 1f, 1.35f, 2.35f)) {
                for (focus in listOf(0f, .2f, .5f, 1f)) for (zoom in listOf(1f, 1.7f, MaxPhotoZoom)) {
                    val b = StudioPhotoCrop(focus, 1f - focus, zoom).bounds(photo, ratio)
                    assertTrue(b.left >= 0f && b.top >= 0f && b.right <= 1f && b.bottom <= 1f)
                    assertEquals(ratio, b.width * photo / b.height, .0001f)
                    assertEquals(1f / zoom, maxOf(b.width, b.height), epsilon)
                }
            }
        }
    }

    @Test fun draftsAndSavedOrientationsAreIndependentAndInvalidPreferencesAreIgnored() {
        val saved = StudioPhotoCrops.fromPreferences(mapOf(
            "photo-crop-landscape" to "0.4,0.55,2.5",
            "photo-crop-portrait" to "0.75,0.25,2.0",
        ))
        val draft = saved.change(true, original)
        assertEquals(StudioPhotoCrop(.4f, .55f, 2.5f), saved.get(true))
        assertEquals(StudioPhotoCrop(.75f, .25f, 2f), draft.get(false))
        assertEquals(original, draft.get(true))
        assertEquals(StudioPhotoCrops(), draft.change(false, original))
        for (bad in listOf(1, "", "0,1", "NaN,.5,2", "0.4,1,Infinity", "2,.5,1", "0,.4,0", "1,0,1,0")) {
            assertEquals(StudioPhotoCrops(), StudioPhotoCrops.fromPreferences(mapOf("photo-crop-landscape" to bad)))
        }
    }
}
