package dev.aah.lab

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate

private const val COLLAPSED_PROGRESS_ROWS = 3
internal const val STUDIO_REPLY_BATCH_MILLIS = 80L

/** Coalesce real cumulative text; never synthesize characters or replay an already finished reply. */
@Composable
internal fun studioBatchedReply(incoming: String): String {
    val current by rememberUpdatedState(incoming)
    var visible by remember { mutableStateOf(incoming) }
    LaunchedEffect(Unit) {
        snapshotFlow { current }.conflate().collect {
            // A buffered notification may have been superseded before this coroutine resumed.
            val newest = current
            if (newest != visible) {
                visible = newest
                // Read the newest snapshot after a burst rather than rendering each delta.
                delay(STUDIO_REPLY_BATCH_MILLIS)
            }
        }
    }
    // Throttle appends only. A replacement or shorter (possibly further redacted) snapshot
    // must take effect in this frame even if the batch is asleep.
    val correction = incoming.takeUnless { it.startsWith(visible) }
    if (correction != null) SideEffect { visible = correction }
    return correction ?: visible
}

@Composable
internal fun StudioLiveReply(text: String) {
    var started by remember { mutableStateOf(false) }
    val opacity by animateFloatAsState(if (started) 1f else .77f, tween(160, easing = StudioEase),
        label = "live reply first appearance")
    LaunchedEffect(Unit) { started = true }
    // Don't make the full reply a live region: screen readers can still read the text on demand.
    Box(Modifier.fillMaxWidth().testTag("studio-live-reply").graphicsLayer { alpha = opacity }) {
        StudioReply(text)
    }
}

internal fun studioFollowTail(previousEnd: Int, newEnd: Int, position: Int, margin: Int, touching: Boolean) =
    !touching && previousEnd != Int.MAX_VALUE && newEnd != Int.MAX_VALUE && newEnd > previousEnd &&
        position >= (previousEnd - margin).coerceAtLeast(0)

@Composable
internal fun StudioFollowConversation(scroll: ScrollState, enabled: Boolean) {
    val margin = with(LocalDensity.current) { 64.dp.roundToPx() }
    if (!enabled) return
    LaunchedEffect(scroll, margin) {
        var previousEnd = scroll.maxValue
        snapshotFlow { scroll.maxValue }.collect { end ->
            // A growing reply changes maxValue, not the reader's old position. Compare with the
            // old end so a user who scrolls up stays put, but near-tail reading follows new chunks.
            val follow = studioFollowTail(previousEnd, end, scroll.value, margin, scroll.isScrollInProgress)
            previousEnd = end
            if (follow) scroll.scrollTo(end)
        }
    }
}

@Composable
internal fun StudioTaskTimeline(rows: List<StudioTimelineEntry>) {
    if (rows.isEmpty()) return
    var reviewing by remember { mutableStateOf(false) }
    val visual = LocalStudioVisuals.current
    val shape = MaterialTheme.shapes.medium
    Surface(Modifier.fillMaxWidth().testTag("studio-task-timeline"), shape = shape, color = visual.readingPanel) {
        Column(Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 8.dp)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 44.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                StudioMark(StudioSymbol.Layers, Modifier.size(17.dp), MaterialTheme.colorScheme.primary)
                Text("任务进度", Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleSmall)
                if (rows.size > COLLAPSED_PROGRESS_ROWS) {
                    StudioIconButton(StudioSymbol.Down, "展开任务进度", onClick = { reviewing = true })
                }
            }
            Column(Modifier.padding(end = 6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                for (entry in rows.takeLast(COLLAPSED_PROGRESS_ROWS)) key(entry.id) {
                    StudioTaskTimelineRow(entry, expanded = false)
                }
            }
        }
    }
    if (reviewing) ToolDialogFrame("任务进度", StudioSymbol.Layers, onDismiss = { reviewing = false }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(rows, key = StudioTimelineEntry::id) { StudioTaskTimelineRow(it, expanded = true) }
        }
    }
}

@Composable
private fun StudioTaskTimelineRow(entry: StudioTimelineEntry, expanded: Boolean) {
    val colors = MaterialTheme.colorScheme
    val (symbol, status) = when (entry.state) {
        StudioTimelineState.WAITING -> StudioSymbol.History to "等待"
        StudioTimelineState.RUNNING -> StudioSymbol.Play to "进行中"
        StudioTimelineState.PASSED -> StudioSymbol.Check to "已完成"
        StudioTimelineState.FAILED -> StudioSymbol.Warning to "失败"
        StudioTimelineState.CANCELLED -> StudioSymbol.Close to "已取消"
    }
    val statusColor = when (entry.state) {
        StudioTimelineState.FAILED -> colors.error
        StudioTimelineState.WAITING, StudioTimelineState.CANCELLED -> colors.onSurfaceVariant
        StudioTimelineState.RUNNING, StudioTimelineState.PASSED -> colors.primary
    }
    Row(
        Modifier.fillMaxWidth().testTag("studio-progress-entry-${entry.id}").padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.Top,
    ) {
        StudioMark(symbol, Modifier.padding(top = 2.dp).size(14.dp), statusColor)
        Column(Modifier.weight(1f)) {
            Text(entry.label, style = MaterialTheme.typography.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
            val detail = entry.detail
            if (!detail.isNullOrBlank() && detail != entry.label) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Text(status, style = MaterialTheme.typography.labelMedium, color = statusColor)
    }
}
