package dev.aah.lab

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

private const val CHECKPOINT_INTERVAL_MS = 5_000L

/** Keep checking thermal state during approval, without polling at the frozen active-time deadline. */
internal suspend fun watchStudioRunBudget(
    awaitingDecision: StateFlow<Boolean>,
    remainingMillis: () -> Long,
    monotonicMillis: () -> Long,
    onTick: suspend () -> Unit,
    onExpired: () -> Unit,
) {
    var nextCheckpoint = monotonicMillis() + CHECKPOINT_INTERVAL_MS
    while (true) {
        val waiting = awaitingDecision.value
        val left = remainingMillis()
        if (left <= 0L) {
            onExpired()
            return
        }
        val untilCheckpoint = nextCheckpoint - monotonicMillis()
        if (untilCheckpoint > 0L) {
            val interval = if (waiting) untilCheckpoint else minOf(untilCheckpoint, left)
            // A phase change re-arms only the active-time budget, not the wall-clock checkpoint.
            val changed = withTimeoutOrNull(interval) {
                awaitingDecision.first { it != waiting }
                true
            }
            if (changed != null) continue
        }
        val now = monotonicMillis()
        // Coalesce missed checkpoints; never replay a backlog after a delayed scheduler wake.
        if (now >= nextCheckpoint) nextCheckpoint = now + CHECKPOINT_INTERVAL_MS
        onTick()
    }
}
