package dev.aah.lab

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp

// Static, local drawing inspired by Universal Code's sketchbook. Draw outside surfaces;
// no extra layout, controls, fonts, per-frame noise or full-page texture.
@Composable
internal fun Modifier.studioInkFrame(shape: Shape, hatched: Boolean = false): Modifier {
    val visual = LocalStudioVisuals.current
    if (visual.mode != StudioThemeMode.SKETCHBOOK || visual.highContrast) return this
    val ink = visual.composerBorder
    return drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val step = 3.dp.toPx()
        val depth = 5.dp.toPx()
        val hatch = if (!hatched) null else Path().apply {
            var x = depth
            while (x < size.width - depth) {
                moveTo(x + depth, size.height - 1f)
                lineTo(x, size.height + depth)
                x += step
            }
            var y = depth
            while (y < size.height - depth) {
                moveTo(size.width + depth, y)
                lineTo(size.width - 1f, y + depth)
                y += step
            }
        }
        onDrawWithContent {
            if (hatch != null) {
                drawPath(hatch, ink, style = Stroke(.9.dp.toPx()))
            } else {
                translate(2.dp.toPx(), 2.dp.toPx()) { drawOutline(outline, Color(0xFFC7C7C7)) }
            }
            drawContent()
            drawOutline(outline, ink, style = Stroke(1.dp.toPx()))
        }
    }
}

@Composable
internal fun Modifier.studioInkTitle(): Modifier {
    val visual = LocalStudioVisuals.current
    if (visual.mode != StudioThemeMode.SKETCHBOOK || visual.highContrast) return this
    val ink = visual.colors.onSurface
    return rotate(-1.4f).drawWithCache {
        val w = size.width
        val h = size.height
        val tip = minOf(3.dp.toPx(), h / 9f)
        val underline = Path().apply {
            moveTo(0f, h - tip * .55f)
            lineTo(w * .42f, h - tip)
            lineTo(w, h - tip * 1.45f)
            lineTo(w * .92f, h - tip * .9f)
            lineTo(w * .18f, h)
            close()
        }
        onDrawBehind { drawPath(underline, ink) }
    }
}

/** A magnifying glass following a little bug, only on a roomy, empty conversation. */
@Composable
internal fun StudioSketchCover() {
    val colors = LocalStudioVisuals.current.colors
    val paper = colors.background
    val ink = colors.onSurface
    Canvas(Modifier.size(164.dp, 90.dp)) {
        scale(size.width / 164f, size.height / 90f, pivot = Offset.Zero) {
            fun line(x1: Float, y1: Float, x2: Float, y2: Float, stroke: Float = 1.4f) =
                drawLine(ink, Offset(x1, y1), Offset(x2, y2), stroke, StrokeCap.Round)
            val trail = Path().apply {
                moveTo(3f, 65f)
                cubicTo(17f, 67f, 43f, 49f, 33f, 34f)
                cubicTo(20f, 20f, 10f, 60f, 60f, 47f)
            }
            drawPath(trail, ink, style = Stroke(1.2f, cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.5f, 4f))))
            line(45f, 18f, 45f, 29f)
            line(40f, 23f, 50f, 23f)
            line(53f, 68f, 102f, 69f, .75f)
            line(59f, 70f, 93f, 71f, .5f)
            line(122f, 18f, 127f, 11f)
            line(126f, 24f, 138f, 20f, 2f)
            line(128f, 31f, 136f, 32f)
            val lens = Offset(90f, 37f)
            rotate(34f, lens) {
                drawRoundRect(ink, Offset(118f, 31f), Size(47f, 12f), CornerRadius(5f))
                drawLine(paper, Offset(129f, 34f), Offset(155f, 34f), 1.1f, StrokeCap.Round)
                drawLine(paper, Offset(125f, 31f), Offset(125f, 43f), 2f)
            }
            drawCircle(paper, 30f, lens)
            drawCircle(ink, 30f, lens, style = Stroke(2.8f))
            drawCircle(ink, 26.4f, Offset(90.5f, 37.4f), style = Stroke(1.1f))
            repeat(4) { i -> line(70f + i * 4f, 29f - i, 79f + i * 4f, 18f - i, .6f) }
            rotate(-27f, lens) {
                repeat(3) { i ->
                    val x = 81f + i * 8f
                    line(x, 34f, x - 2f, 26f)
                    line(x, 41f, x - 3f, 49f)
                }
                drawCircle(ink, 6.4f, Offset(102f, 37f))
                line(104f, 33f, 108f, 27f)
                line(104f, 41f, 109f, 45f)
                drawOval(paper, Offset(77f, 29f), Size(22f, 16f))
                drawOval(ink, Offset(77f, 29f), Size(22f, 16f), style = Stroke(1.8f))
                line(77f, 37f, 98f, 37f)
                repeat(2) { i ->
                    drawCircle(ink, 1.85f, Offset(85f + i * 8f, 33.5f))
                    drawCircle(ink, 1.65f, Offset(84f + i * 8f, 40.5f))
                }
                drawCircle(paper, 1.1f, Offset(104f, 35f))
            }
        }
    }
}
