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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate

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
internal fun StudioPublicWorkRecordCard(attempts: List<StudioPublicWorkAttempt>) {
    val latest = attempts.lastOrNull() ?: return
    val recent = latest.steps.lastOrNull()
    var reviewing by remember { mutableStateOf(false) }
    val visual = LocalStudioVisuals.current
    val shape = MaterialTheme.shapes.medium
    Surface(Modifier.fillMaxWidth().testTag("studio-task-timeline"), shape = shape, color = visual.readingPanel) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .studioControl(shape, pressedScale = .985f, onClickLabel = "查看工作记录") { reviewing = true }
                .semantics { contentDescription = "查看工作记录" }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            StudioMark(StudioSymbol.Layers, Modifier.size(17.dp), MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text("工作记录", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                val summary = recent?.let { it.kind.title + " · " + it.state.title } ?: latest.attemptOutcomeTitle()
                if (summary != null) Text(summary, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            StudioMark(StudioSymbol.Chevron, Modifier.size(14.dp), MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (reviewing) ToolDialogFrame("工作记录", StudioSymbol.Layers, onDismiss = { reviewing = false }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (attempt in attempts.asReversed()) {
                item(key = "attempt-" + attempt.number) {
                    val title = "第 " + attempt.number + " 次执行"
                    val state = attempt.attemptOutcomeTitle()
                    Text(if (state == null) title else "$title · $state",
                        Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                }
                items(attempt.steps, key = { "step-" + attempt.number + "-" + it.id }) {
                    StudioPublicWorkRow(it, attempt.number)
                }
            }
        }
    }
}

private fun StudioPublicWorkAttempt.attemptOutcomeTitle(): String? =
    if (outcome == StudioPublicWorkState.PASSED) "已保存最终答复" else outcome?.title

@Composable
private fun StudioPublicWorkRow(entry: StudioPublicWorkStep, attempt: Int) {
    val colors = MaterialTheme.colorScheme
    val symbol = when (entry.state) {
        StudioPublicWorkState.WAITING, StudioPublicWorkState.UNCONFIRMED -> StudioSymbol.History
        StudioPublicWorkState.RUNNING -> StudioSymbol.Play
        StudioPublicWorkState.PASSED -> StudioSymbol.Check
        StudioPublicWorkState.FAILED, StudioPublicWorkState.BLOCKED -> StudioSymbol.Warning
        StudioPublicWorkState.CANCELLED -> StudioSymbol.Close
    }
    val statusColor = when (entry.state) {
        StudioPublicWorkState.FAILED -> colors.error
        StudioPublicWorkState.RUNNING, StudioPublicWorkState.PASSED -> colors.primary
        else -> colors.onSurfaceVariant
    }
    Row(
        Modifier.fillMaxWidth().testTag("studio-progress-entry-$attempt-" + entry.id).padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.Top,
    ) {
        StudioMark(symbol, Modifier.padding(top = 2.dp).size(14.dp), statusColor)
        Text(entry.kind.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(entry.state.title, style = MaterialTheme.typography.labelMedium, color = statusColor)
    }
}
