// Kotlin/Compose adaptation of Universal Code 95b9e31bbc003a183c135bc708d63c10219ed205:
// web/src/v2/mist.css [data-mist-preview] and web/src/styles.css --universal-code-window.
package dev.aah.lab

import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import kotlin.math.max
import kotlin.math.sqrt

// Keep every gradient stop and glow channel at 0x5B or below. At 0% tint this
// bounds the brightest possible backdrop, including overlaps from both glows.
private val MistUpperGlow = Color(0xFF5A585B)

/** The same local backdrop for the workbench and thumbnail; never sample another window. */
@Composable
internal fun Modifier.studioWindowBackground(visual: StudioVisuals = LocalStudioVisuals.current): Modifier {
    if (!visual.useGlass) return background(visual.colors.background)
    if (visual.mode != StudioThemeMode.MIST) return drawWithCache {
        if (size.isEmpty()) return@drawWithCache onDrawBehind {}
        val dark = visual.isDark
        val sky = Brush.linearGradient(if (dark) {
            listOf(Color(0xFF192441), Color(0xFF23243B), Color(0xFF0C1427))
        } else {
            listOf(Color(0xFFDCE8FB), Color(0xFFF5F5FF), Color(0xFFDEE8FA))
        })
        val rose = mistGlow(.22f, .57f, .51f, if (dark) Color(0xFF463441) else Color(0xFFFDE8E5))
        val blue = mistGlow(.77f, .26f, .42f, if (dark) Color(0xFF253B5B) else Color(0xFFC8DCFC))
        onDrawBehind {
            drawRect(sky)
            rose()
            blue()
        }
    }
    val tint = visual.mistBackdropTint
    // At full opacity, paint only the solid tint; never create gradient shaders.
    if (tint.alpha == 1f) return background(tint)
    return drawWithCache {
        if (size.isEmpty()) return@drawWithCache onDrawBehind {}
        // CSS 125deg is clockwise from up. Project the rectangle onto this
        // direction so the gradient's stops stay put on tall and wide screens.
        val direction = Offset(.819152f, .573576f)
        val extent = direction * ((size.width * direction.x + size.height * direction.y) / 2f)
        val sky = Brush.linearGradient(
            0f to Color(0xFF404147), .44f to Color(0xFF2C2D31),
            .76f to Color(0xFF494A50), 1f to Color(0xFF36373D),
            start = size.center - extent, end = size.center + extent,
        )
        val lowerLeft = mistGlow(.12f, .77f, .43f, Color(0xFF53555A))
        val upperRight = mistGlow(.69f, .17f, .36f, MistUpperGlow)
        onDrawBehind {
            drawRect(sky)
            lowerLeft()
            upperRight()
            if (tint.alpha > 0f) drawRect(tint)
        }
    }
}

// CSS radial-gradient(ellipse ...): farthest-corner radii are sqrt(2) times
// the distances to the farthest sides. Fade to transparent with the same hue.
private fun CacheDrawScope.mistGlow(x: Float, y: Float, stop: Float, color: Color): DrawScope.() -> Unit {
    val center = Offset(size.width * x, size.height * y)
    val rx = size.width * max(x, 1f - x) * sqrt(2f) * stop
    val ry = size.height * max(y, 1f - y) * sqrt(2f) * stop
    val brush = Brush.radialGradient(listOf(color, color.copy(alpha = 0f)), center, rx)
    return {
        scale(1f, ry / rx, pivot = center) {
            drawCircle(brush, radius = rx, center = center)
        }
    }
}
