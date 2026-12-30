package dev.aah.lab

import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.res.Resources
import android.content.Intent
import android.provider.CalendarContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.launch
// Exact host record lines are presentation codes, not model prompts or event fields.
internal const val CALENDAR_APPROVAL_TITLE = "@aah/calendar/approval-title/v1"
internal const val CALENDAR_APPROVAL_WAIT = "@aah/calendar/approval-wait/v1"
internal const val CALENDAR_APPROVAL_SCOPE = "@aah/calendar/approval-scope/v1"
internal const val CALENDAR_SENSITIVE_LOG = "@aah/calendar/rejected-sensitive/v1"
internal const val CALENDAR_BLOCKED_COMPLETION = "@aah/calendar/completion-blocked/v1"

internal fun calendarCreatePrompt(plan: CalendarApprovalPlan) =
    StudioApprovalPrompt(CALENDAR_APPROVAL_TITLE, CALENDAR_APPROVAL_SCOPE,
        plan.previewDetails(), calendarCreate = true)

// Translate only exact calendar host status/log lines at display time. Never transform user
// messages, model replies, dates, calendar fields, tool schemas or the recorded tool response.
internal fun calendarStatusText(resources: Resources, text: String): String {
    if (!text.contains("@aah/calendar/")) return text
    return text.splitToSequence('\n').joinToString("\n") { line ->
        val id = when (line) {
            CALENDAR_APPROVAL_TITLE -> R.string.studio_calendar_create_title
            CALENDAR_APPROVAL_WAIT -> R.string.studio_calendar_waiting_status
            CALENDAR_SENSITIVE_LOG -> R.string.studio_calendar_sensitive_text
            CALENDAR_BLOCKED_COMPLETION -> R.string.studio_calendar_blocked_completion
            else -> null
        }
        if (id == null) line else resources.getString(id)
    }
}

internal fun StudioTaskExecution.waitForApproval(prompt: StudioApprovalPrompt) = checkpoint {
    it.copy(phase = RunPhase.WAITING, step = prompt.title,
        reason = if (prompt.calendarCreate) CALENDAR_APPROVAL_WAIT else "等待确认 · " + prompt.title)
}

internal fun StudioTaskExecution.recordRunnerLine(detail: String) = checkpoint {
    val logged = it.note(detail)
    if (it.phase == RunPhase.WAITING) logged else logged.copy(step = detail.lineSequence().first().take(110),
        stepProjectId = null)
}

internal fun calendarEventViewIntent(rowId: Long): Intent =
    Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, rowId))

/** User-initiated and entirely local: composing a reply performs no provider read and launches nothing. */
@Composable
internal fun StudioCalendarResults(run: StudioRun) {
    val proofs = remember(run.evidence, run.executed, run.deviceAssistant) { run.calendarViewProofs() }
    for ((index, proof) in proofs.withIndex()) key(proof) {
        StudioCalendarResult(proof, index + 1)
    }
}

@Composable
private fun StudioCalendarResult(proof: CalendarEventProof, index: Int) {
    val activity = LocalActivity.current as? ComponentActivity
    val active by rememberUpdatedState(LocalStudioActive.current)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<CalendarViewResult?>(null) }
    fun inspect(open: Boolean) {
        if (!active || busy || activity == null) return
        busy = true
        scope.launch {
            try {
                val provider = DeviceCalendarTools(activity, { false })
                result = viewOwnedCalendarEvent(proof, open, provider::readProof) { rowId ->
                    if (!active || !activity.hasWindowFocus() || activity.getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
                        !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                        activity.isFinishing || activity.isDestroyed) false
                    else try {
                        activity.startActivity(calendarEventViewIntent(rowId))
                        true
                    } catch (_: ActivityNotFoundException) { false } catch (_: SecurityException) { false }
                }
            } finally { busy = false }
        }
    }
    Column {
        TextButton(onClick = { inspect(false) }, enabled = active && !busy && activity != null) {
            Text(stringResource(R.string.studio_calendar_view_result, index))
        }
        result?.let { seen ->
            val label = when (seen.state) {
                CalendarViewState.READ_BACK -> R.string.studio_calendar_view_verified
                CalendarViewState.HANDED_OFF -> R.string.studio_calendar_view_handoff
                CalendarViewState.LOCAL_ONLY -> R.string.studio_calendar_view_local
                CalendarViewState.UNAVAILABLE -> R.string.studio_calendar_view_unavailable
            }
            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
            seen.details?.let { event ->
                Text(event.title)
                Text(event.rangeText(), style = MaterialTheme.typography.bodySmall)
                event.location?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                TextButton(onClick = { inspect(true) }, enabled = !busy && active) {
                    Text(stringResource(R.string.studio_calendar_open_external))
                }
            }
        }
    }
}
