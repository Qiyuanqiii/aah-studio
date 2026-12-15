package dev.aah.lab

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.dp

/** Inset from the real option bounds, shared by the moving fill and the ink mask. */
internal fun DrawScope.studioChoiceFillBounds(option: Rect, line: Float): Rect {
    val x = line / 2
    val y = 5.dp.toPx() + x
    val left = option.left + x
    val top = option.top + y
    return Rect(left, top, (option.right - x).coerceAtLeast(left), (option.bottom - y).coerceAtLeast(top))
}

@Composable
internal fun Modifier.studioChoiceMotionInk(
    frame: StudioSelectionFrame, shape: Shape, selected: Boolean, inside: Color, outside: Color,
): Modifier {
    var artwork by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val paint = remember { Paint() }
    return onPlaced { artwork = it }.drawWithContent {
        val moving = frame.rectInItem(artwork)
        if (moving == null) {
            drawContent()
            return@drawWithContent
        }
        val bounds = studioChoiceFillBounds(moving, 1.dp.toPx())
        val layer = Rect(Offset.Zero, size)
        if (!selected && !layer.overlaps(bounds)) {
            drawContent()
            return@drawWithContent
        }

        // Recolor just the glyphs in this small text layer. SrcAtop preserves
        // their alpha, with the same rounded contour used to draw the fill.
        val canvas = drawContext.canvas
        canvas.saveLayer(layer, paint)
        try {
            drawContent()
            if (selected) drawRect(outside, blendMode = BlendMode.SrcAtop)
            if (layer.overlaps(bounds)) {
                val outline = shape.createOutline(bounds.size, layoutDirection, this)
                translate(bounds.left, bounds.top) {
                    drawOutline(outline, inside, blendMode = BlendMode.SrcAtop)
                }
            }
        } finally {
            canvas.restore()
        }
    }
}
