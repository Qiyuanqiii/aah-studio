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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate

internal const val STUDIO_REPLY_BATCH_MILLIS = 80L
private const val INLINE_WORK_STEPS = 4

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

internal val StudioTailMargin = 64.dp

internal fun studioFollowTail(previousEnd: Int, newEnd: Int, position: Int, margin: Int, touching: Boolean) =
    !touching && previousEnd != Int.MAX_VALUE && newEnd != Int.MAX_VALUE && newEnd > previousEnd &&
        position >= (previousEnd - margin).coerceAtLeast(0)

@Composable
internal fun StudioFollowConversation(scroll: ScrollState, enabled: Boolean) {
    val margin = with(LocalDensity.current) { StudioTailMargin.roundToPx() }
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
internal fun StudioPublicWorkRecordCard(
    changeId: String,
    attempts: List<StudioPublicWorkAttempt>,
    expanded: Boolean,
    onExpanded: (Boolean) -> Unit,
    readPage: StudioWorkPageReader? = null,
    knownSavedWork: Boolean = false,
    actualAttempt: Int? = null,
) {
    val latest = attempts.currentWorkAttempt(actualAttempt)
    if (latest == null && !knownSavedWork && attempts.isEmpty()) return
    // Archived turns stay lazy when folded. Current cards share a read with expanded history.
    val displaySource = remember(changeId, actualAttempt, readPage) { readPage?.let(::StudioWorkDisplaySource) }
    val head = if (displaySource != null && (actualAttempt != null || expanded))
        StudioReadWorkHead(changeId, actualAttempt, latest, displaySource) else StudioWorkDisplayHead()
    val device = currentDeviceReceipt(attempts, actualAttempt, head.page, expectsDurablePage = readPage != null)
    val recent = latest?.steps?.lastOrNull()?.takeUnless { it.kind.isDeviceAction }
    val summaryAttempt = latest ?: head.page?.attempts?.currentWorkAttempt(actualAttempt)
    var reviewing by remember(changeId) { mutableStateOf(false) }
    val toggleLabel = stringResource(if (expanded) R.string.studio_public_work_collapse else R.string.studio_public_work_expand)
    val visual = LocalStudioVisuals.current
    val shape = MaterialTheme.shapes.medium
    Surface(Modifier.fillMaxWidth().testTag("studio-task-timeline"), shape = shape, color = visual.readingPanel) {
        Column {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .studioControl(shape, pressedScale = .985f, onClickLabel = toggleLabel) { onExpanded(!expanded) }
                    .semantics { contentDescription = toggleLabel }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                StudioMark(StudioSymbol.Layers, Modifier.size(17.dp), MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.studio_public_work_title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                    val summary = if (recent == null) summaryAttempt?.attemptOutcomeTitle()?.takeIf { device == null } else
                        stringResource(R.string.studio_public_work_status_pair, recent.displayTitle(), recent.state.displayTitle())
                    if (summary != null) Text(summary, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                StudioMark(StudioSymbol.Down, Modifier.size(14.dp).graphicsLayer { rotationZ = if (expanded) 180f else 0f },
                    MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!expanded && device != null) {
                StudioDeviceOutcomeSummary(device, Modifier.padding(start = 35.dp, end = 12.dp, bottom = 10.dp))
            }
            if (expanded) {
                // Use the enclosing conversation's scroll; this bounded inline list never takes focus.
                Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 8.dp)
                    .testTag("studio-task-inline-work"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (displaySource != null) {
                        StudioInlineWorkHistory(changeId, attempts, displaySource, actualAttempt, head)
                    } else if (attempts.isNotEmpty()) {
                        val visible = latest ?: attempts.last()
                        StudioWorkAttemptHeading(visible)
                        for (step in visible.steps.takeLast(INLINE_WORK_STEPS)) key(visible.number, step.id) {
                            StudioPublicWorkRow(step, visible.number)
                        }
                        if (attempts.size > 1 || visible.steps.size > INLINE_WORK_STEPS) {
                            TextButton(onClick = { reviewing = true }) { Text(stringResource(R.string.studio_public_work_view_all)) }
                        }
                    }
                }
            }
        }
    }
    if (reviewing && LocalStudioActive.current) ToolDialogFrame(
        stringResource(R.string.studio_public_work_all), StudioSymbol.Layers, onDismiss = { reviewing = false },
        dismissLabel = stringResource(R.string.studio_public_work_close),
    ) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "retention-policy") {
                Text(
                    stringResource(R.string.studio_public_work_retention, MAX_WORK_ATTEMPTS, MAX_WORK_STEPS),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            for (attempt in attempts.asReversed()) {
                item(key = "attempt-" + attempt.number) { StudioWorkAttemptHeading(attempt) }
                items(attempt.steps, key = { "step-" + attempt.number + "-" + it.id }) {
                    StudioPublicWorkRow(it, attempt.number)
                }
            }
        }
    }
}

@Composable
private fun StudioPublicWorkAttempt.attemptOutcomeTitle(): String? =
    if (outcome == StudioPublicWorkState.PASSED) stringResource(R.string.studio_public_work_saved_reply)
    else outcome?.displayTitle()

@Composable
internal fun StudioWorkAttemptHeading(attempt: StudioPublicWorkAttempt) {
    val title = stringResource(R.string.studio_public_work_attempt, attempt.number)
    val state = attempt.attemptOutcomeTitle()
    Text(if (state == null) title else stringResource(R.string.studio_public_work_status_pair, title, state),
        Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
}

@Composable
internal fun StudioPublicWorkRow(entry: StudioPublicWorkStep, attempt: Int) {
    if (entry.kind.isDeviceAction) {
        StudioDeviceOutcomeSummary(entry, Modifier.fillMaxWidth().testTag("studio-progress-entry-$attempt-" + entry.id))
        return
    }
    val colors = MaterialTheme.colorScheme
    val symbol = when (entry.state) {
        StudioPublicWorkState.WAITING, StudioPublicWorkState.UNCONFIRMED, StudioPublicWorkState.OBSERVED,
        StudioPublicWorkState.SUBMITTED -> StudioSymbol.History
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
        Column(Modifier.weight(1f)) {
            Text(entry.displayTitle(), style = MaterialTheme.typography.bodyMedium)
            entry.junit?.let { Text(it.displayHeadline(), style = MaterialTheme.typography.bodySmall) }
        }
        Text(entry.state.displayTitle(), style = MaterialTheme.typography.labelMedium, color = statusColor)
    }
}

@Composable
private fun StudioPublicWorkStep.displayTitle(): String {
    val title = kind.displayTitle()
    return projectCode?.let { "$title · $it" } ?: title
}

@Composable
internal fun StudioPublicWorkKind.displayTitle() = stringResource(when (this) {
    StudioPublicWorkKind.READ_FILE -> R.string.studio_public_work_kind_read_file
    StudioPublicWorkKind.LIST_FILES -> R.string.studio_public_work_kind_list_files
    StudioPublicWorkKind.SEARCH -> R.string.studio_public_work_kind_search
    StudioPublicWorkKind.EDIT_FILE -> R.string.studio_public_work_kind_edit_file
    StudioPublicWorkKind.APPLY_PATCH -> R.string.studio_public_work_kind_apply_patch
    StudioPublicWorkKind.PREPARE_PROJECT -> R.string.studio_public_work_kind_prepare_project
    StudioPublicWorkKind.READ_GIT -> R.string.studio_public_work_kind_read_git
    StudioPublicWorkKind.GIT_COMMIT -> R.string.studio_public_work_kind_git_commit
    StudioPublicWorkKind.GIT_PUSH -> R.string.studio_public_work_kind_git_push
    StudioPublicWorkKind.COMPILE_TEST -> R.string.studio_public_work_kind_compile_test
    StudioPublicWorkKind.JUNIT -> R.string.studio_public_work_kind_junit
    StudioPublicWorkKind.BUILD -> R.string.studio_public_work_kind_build
    StudioPublicWorkKind.SUBMIT_GRADLE -> R.string.studio_public_work_kind_submit_gradle
    StudioPublicWorkKind.CHECK_GRADLE -> R.string.studio_public_work_kind_check_gradle
    StudioPublicWorkKind.READ_GRADLE_LOG -> R.string.studio_public_work_kind_read_gradle_log
    StudioPublicWorkKind.REQUEST_STOP_GRADLE -> R.string.studio_public_work_kind_request_stop_gradle
    StudioPublicWorkKind.INSTALL -> R.string.studio_public_work_kind_install
    StudioPublicWorkKind.VERIFY_UI -> R.string.studio_public_work_kind_verify_ui
    StudioPublicWorkKind.DELIVERY -> R.string.studio_public_work_kind_delivery
    StudioPublicWorkKind.PROGRESS -> R.string.studio_public_work_kind_progress
    StudioPublicWorkKind.USER_DECISION -> R.string.studio_public_work_kind_user_decision
    StudioPublicWorkKind.CHILD_TASK -> R.string.studio_public_work_kind_child_task
    StudioPublicWorkKind.PROJECT_SCRIPT -> R.string.studio_public_work_kind_project_script
    StudioPublicWorkKind.SKILL -> R.string.studio_public_work_kind_skill
    StudioPublicWorkKind.ATTACHMENT -> R.string.studio_public_work_kind_attachment
    StudioPublicWorkKind.DATABASE -> R.string.studio_public_work_kind_database
    StudioPublicWorkKind.WEB -> R.string.studio_public_work_kind_web
    StudioPublicWorkKind.MCP -> R.string.studio_public_work_kind_mcp
    StudioPublicWorkKind.APPROVAL -> R.string.studio_public_work_kind_approval
    StudioPublicWorkKind.SCOPE_CHANGE -> R.string.studio_public_work_kind_scope_change
    StudioPublicWorkKind.MODEL_REQUEST -> R.string.studio_public_work_kind_model_request
    StudioPublicWorkKind.DIRECT_JUNIT -> R.string.studio_public_work_kind_direct_junit
    StudioPublicWorkKind.GENERIC_TOOL -> R.string.studio_public_work_kind_generic_tool
    StudioPublicWorkKind.DEVICE_OPEN -> R.string.studio_device_work_open
    StudioPublicWorkKind.DEVICE_CLICK -> R.string.studio_device_work_click
    StudioPublicWorkKind.DEVICE_SET_ALARM -> R.string.studio_device_work_set_alarm
    StudioPublicWorkKind.DEVICE_CANCEL_ALARM -> R.string.studio_device_work_cancel_alarm
    StudioPublicWorkKind.DEVICE_ADD_EVENT -> R.string.studio_device_work_add_event
    StudioPublicWorkKind.DEVICE_CANCEL_EVENT -> R.string.studio_device_work_cancel_event
})

@Composable
private fun StudioPublicWorkState.displayTitle() = stringResource(when (this) {
    StudioPublicWorkState.WAITING -> R.string.studio_public_work_state_waiting
    StudioPublicWorkState.RUNNING -> R.string.studio_public_work_state_running
    StudioPublicWorkState.PASSED -> R.string.studio_public_work_state_passed
    StudioPublicWorkState.FAILED -> R.string.studio_public_work_state_failed
    StudioPublicWorkState.CANCELLED -> R.string.studio_public_work_state_cancelled
    StudioPublicWorkState.BLOCKED -> R.string.studio_public_work_state_blocked
    StudioPublicWorkState.UNCONFIRMED -> R.string.studio_public_work_state_unconfirmed
    StudioPublicWorkState.OBSERVED -> R.string.studio_public_work_state_observed
    StudioPublicWorkState.SUBMITTED -> R.string.studio_device_work_submitted
})

@Composable
private fun StudioJUnitCounts.displayHeadline(): String =
    if (failures == 0) stringResource(
        R.string.studio_public_work_junit_counts,
        pluralStringResource(R.plurals.studio_public_work_junit_passed, tests, tests),
    ) else stringResource(
        R.string.studio_public_work_junit_failure,
        pluralStringResource(R.plurals.studio_public_work_junit_tests, tests, tests),
        pluralStringResource(R.plurals.studio_public_work_junit_failed, failures, failures),
    )
