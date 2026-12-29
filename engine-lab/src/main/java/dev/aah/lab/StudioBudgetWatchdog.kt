package dev.aah.lab

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

private const val CHECKPOINT_INTERVAL_MS = 5_000L

/** Keep checking thermal state during approval, without polling at the frozen active-time deadline. */
internal suspend fun watchStudioRunBudget(
    awaitingDecision: StateFlow<Boolean>,
    remainingMillis: () -> Long,
    onTick: suspend () -> Unit,
    onExpired: () -> Unit,
) {
    while (true) {
        val waiting = awaitingDecision.value
        val left = remainingMillis()
        if (left <= 0L) {
            onExpired()
            return
        }
        val interval = if (waiting) CHECKPOINT_INTERVAL_MS else minOf(CHECKPOINT_INTERVAL_MS, left)
        // Observe the current value as well as future changes: leaving approval must re-arm even
        // a one-millisecond budget immediately, rather than granting another entire checkpoint.
        val changed = withTimeoutOrNull(interval) {
            awaitingDecision.first { it != waiting }
            true
        }
        if (changed == null) onTick()
    }
}
