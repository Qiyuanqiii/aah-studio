package dev.aah.lab

import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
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
import java.time.format.DateTimeFormatter

private val calendarTimeFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm XXX")

internal fun DeviceCalendarEvent.rangeText(): String =
    "${start.atZone(zone).format(calendarTimeFormat)} → ${end.atZone(zone).format(calendarTimeFormat)} · ${zone.id}"

internal fun calendarCreatePrompt(context: Context, details: DeviceCalendarEvent, safe: (String) -> String) =
    StudioApprovalPrompt(context.getString(R.string.studio_calendar_create_title),
        context.getString(R.string.studio_calendar_create_scope),
        listOfNotNull(safe(details.title), details.rangeText(), details.location?.let(safe)), calendarCreate = true)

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
