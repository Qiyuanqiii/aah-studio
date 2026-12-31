package dev.aah.lab

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val CONTEXT_RING = "context-window"

@Composable
internal fun StudioUsageStrip(record: StudioTaskRecord?) {
    if (record?.run?.kind?.let { it != RunKind.MODEL } == true) return
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        val textWidth = maxWidth / LocalDensity.current.fontScale
        val compact = textWidth < 400.dp
        val stacked = textWidth < 300.dp && maxHeight >= 300.dp
        val resources = LocalResources.current
        val status = remember(record, compact, resources, LocalConfiguration.current) {
            studioUsageStatus(record, compact, resources.usageText())
        }
        val latest = stringResource(if (compact) R.string.studio_home_usage_last else R.string.studio_home_usage_rate)
        val cache = stringResource(if (compact) R.string.studio_home_usage_cache else R.string.studio_home_usage_hit)
        val context = stringResource(R.string.studio_home_usage_context)
        val value = SpanStyle(color = colors.onSurface)
        val label = buildAnnotatedString {
            // Keep the localized empty-state announcement, without three placeholder counters.
            if (record == null) {
                append(status.description)
                return@buildAnnotatedString
            }
            append("$latest ")
            withStyle(value) { append(status.speed) }
            append(" · $cache ")
            withStyle(value) { append(status.cache) }
            append(if (stacked) "\n" else " · ")
            if (!compact) append("$context ")
            appendInlineContent(CONTEXT_RING, context)
            append(' ')
            withStyle(value) { append(status.context) }
        }
        val ring = InlineTextContent(Placeholder(14.sp, 14.sp, PlaceholderVerticalAlign.TextCenter)) {
            ContextRing(status.contextFraction)
        }
        Text(label, Modifier.align(Alignment.Center).studioPhotoBacking(10.dp, 2.dp)
            .horizontalScroll(rememberScrollState())
            .clearAndSetSemantics { contentDescription = status.description },
            inlineContent = mapOf(CONTEXT_RING to ring),
            color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center, softWrap = false, maxLines = if (stacked) 2 else 1)
    }
}

@Composable
private fun ContextRing(fraction: Float?) {
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.fillMaxSize()) {
        // dsh ContextMeter uses a 14-unit box, a 2-unit stroke and a clockwise arc from noon.
        val unit = size.minDimension / 14f
        val radius = 5.5f * unit
        val stroke = Stroke(2f * unit)
        drawCircle(colors.outlineVariant, radius, style = stroke)
        if (fraction != null && fraction > 0f) {
            drawArc(colors.primary, -90f, 360f * fraction, useCenter = false,
                topLeft = center - Offset(radius, radius), size = Size(2f * radius, 2f * radius), style = stroke)
        }
    }
}
