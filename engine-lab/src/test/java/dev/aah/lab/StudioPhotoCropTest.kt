package dev.aah.lab

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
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
