package dev.aah.lab

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    val owner = currentCoroutineContext()
    var nextCheckpoint = monotonicMillis() + CHECKPOINT_INTERVAL_MS
    while (true) {
        // Neither the overdue path nor a synchronous checkpoint necessarily suspends.
        owner.ensureActive()
        val waiting = awaitingDecision.value
        val left = remainingMillis()
        if (left <= 0L) {
            owner.ensureActive()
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
        owner.ensureActive()
        onTick()
        // Persistence may itself span several timer slots. Skip them in O(1), without
        // replaying writes or shifting the next check away from the five-second cadence.
        val finished = monotonicMillis()
        if (finished >= nextCheckpoint) {
            val intoInterval = (finished - nextCheckpoint) % CHECKPOINT_INTERVAL_MS
            nextCheckpoint = finished + (CHECKPOINT_INTERVAL_MS - intoInterval)
        }
    }
}
