package dev.aah.lab

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

private const val SelectionStretch = .32f
private const val SelectionRecoilStart = .76f
private val SelectionLead = CubicBezierEasing(.18f, .47f, .36f, 1f)
private val SelectionTail = CubicBezierEasing(.37f, 0f, .40f, 1f)

private fun mix(start: Float, end: Float, fraction: Float) = start + (end - start) * fraction

/** Measured content coordinates already have their physical direction, including RTL. */
internal fun studioSelectionMotionFrame(
    from: Rect, target: Rect, progress: Float, recoilPx: Float,
    widthLimit: Float = maxOf(from.width, target.width) * (1f + SelectionStretch),
): Rect {
    if (progress <= 0f) return from
    if (progress >= 1f || from == target) return target
    val dx = target.center.x - from.center.x
    if (progress >= SelectionRecoilStart) {
        // The trailing edge squeezes inward once. It never overflows the destination slot.
        val phase = (progress - SelectionRecoilStart) / (1f - SelectionRecoilStart)
        val pulse = sin(PI * phase).toFloat()
        val recoil = minOf(recoilPx, target.width * .08f, abs(dx) * .25f) * pulse * pulse
        return if (dx >= 0f) target.copy(left = target.left + recoil)
        else target.copy(right = target.right - recoil)
    }
    val travel = progress / SelectionRecoilStart
    val lead = SelectionLead.transform(travel)
    val tail = SelectionTail.transform(travel)
    val left = mix(from.left, target.left, if (dx <= 0f) lead else tail)
    val right = mix(from.right, target.right, if (dx >= 0f) lead else tail)
    val low = minOf(from.width, target.width) * .65f
    val high = maxOf(widthLimit, from.width, target.width)
    val top = mix(from.top, target.top, lead)
    val bottom = mix(from.bottom, target.bottom, lead)
    return if (dx >= 0f) Rect(left.coerceIn(right - high, right - low), top, right, bottom)
    else Rect(left, top, right.coerceIn(left + low, left + high), bottom)
}

private class StudioSelectionMotion(initialIndex: Int) {
    val current = mutableStateOf<Rect?>(null)
    var selected = initialIndex
    var pendingRecoil = false
    var nominalWidth = 0f
}

@Composable
internal fun animateStudioSelectionMotion(index: Int, target: Rect?, recoil: Dp): State<Rect?> {
    val motion = remember { StudioSelectionMotion(index) }
    val recoilPx = with(LocalDensity.current) { recoil.toPx() }
    val stretchLimitPx = with(LocalDensity.current) { 24.dp.toPx() }
    LaunchedEffect(index, target, recoilPx, stretchLimitPx) {
        if (motion.selected != index) {
            motion.selected = index
            motion.pendingRecoil = true
        }
        val from = motion.current.value
        if (from == null || target == null || from == target ||
            coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
            motion.current.value = target
            if (target != null) motion.nominalWidth = target.width
            motion.pendingRecoil = false
            return@LaunchedEffect
        }

        // Retarget from the drawn edges, but do not feed any stretched width back to the cap.
        val nominal = maxOf(motion.nominalWidth, target.width)
        val widthLimit = nominal + minOf(nominal * SelectionStretch, stretchLimitPx)
        val recoilNow = if (motion.pendingRecoil) recoilPx else 0f
        animate(0f, 1f, animationSpec = tween(296, easing = LinearEasing)) { progress, _ ->
            motion.current.value = studioSelectionMotionFrame(from, target, progress, recoilNow, widthLimit)
        }
        motion.current.value = target
        motion.nominalWidth = target.width
        motion.pendingRecoil = false
    }
    return motion.current
}

/** Optional access for segment text, which can follow the exact travelling fill color. */
internal class StudioSelectionFrame {
    internal var stripCoordinates: LayoutCoordinates? = null
    internal var geometry: State<Rect?>? = null
    internal var settled: State<Rect?>? = null

    fun rectInItem(item: LayoutCoordinates?): Rect? {
        val rect = geometry?.value ?: return null
        if (rect == settled?.value) return null
        val strip = stripCoordinates
        if (strip?.isAttached != true || item?.isAttached != true) return null
        return Rect(item.localPositionOf(strip, rect.topLeft), item.localPositionOf(strip, rect.bottomRight))
    }
}
