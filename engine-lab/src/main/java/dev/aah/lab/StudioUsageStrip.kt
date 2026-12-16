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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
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
        val unknown = stringResource(R.string.studio_ui_usage_unknown)
        val exceeded = stringResource(R.string.studio_ui_usage_over_window)
        val recent = stringResource(if (compact) R.string.studio_ui_usage_recent_short else R.string.studio_ui_usage_recent)
        val cache = stringResource(if (compact) R.string.studio_ui_usage_cache_short else R.string.studio_ui_usage_cache)
        val context = stringResource(R.string.studio_ui_usage_context)
        val status = remember(record, compact, unknown, exceeded) { studioUsageStatus(record, compact, unknown, exceeded) }
        val run = record?.run?.takeIf { it.kind == RunKind.MODEL }
        val hits = run?.inputCache
        val caption = if (run == null) stringResource(R.string.studio_ui_usage_empty) else listOf(
            stringResource(R.string.studio_ui_usage_speed_summary, status.speed),
            if (hits == null) stringResource(R.string.studio_ui_usage_cache_unknown) else
                stringResource(R.string.studio_ui_usage_cache_summary, hits.hitPercent, hits.reports, run.requests),
            stringResource(R.string.studio_ui_usage_context_summary, status.context),
        ).joinToString(". ")
        val value = SpanStyle(color = colors.onSurface)
        val label = buildAnnotatedString {
            append(recent)
            append(' ')
            withStyle(value) { append(status.speed) }
            append(" · ")
            append(cache)
            append(' ')
            withStyle(value) { append(status.cache) }
            append(if (stacked) "\n" else " · ")
            if (!compact) {
                append(context)
                append(' ')
            }
            appendInlineContent(CONTEXT_RING, context)
            append(' ')
            withStyle(value) { append(status.context) }
        }
        val ring = InlineTextContent(Placeholder(14.sp, 14.sp, PlaceholderVerticalAlign.TextCenter)) {
            ContextRing(status.contextFraction)
        }
        Text(label, Modifier.align(Alignment.Center).horizontalScroll(rememberScrollState())
            .clearAndSetSemantics { contentDescription = caption },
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
