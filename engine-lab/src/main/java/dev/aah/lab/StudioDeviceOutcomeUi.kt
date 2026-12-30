package dev.aah.lab

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** Read-only: opening history or recomposing cannot request permissions, run tools or retry. */
@Composable
internal fun StudioDeviceOutcomeSummary(step: StudioPublicWorkStep, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(stringResource(R.string.studio_device_work_heading, step.kind.displayTitle()),
            style = MaterialTheme.typography.labelLarge)
        Text(stringResource(step.deviceOutcomeText()), style = MaterialTheme.typography.bodyMedium,
            color = if (step.state == StudioPublicWorkState.FAILED) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal fun StudioPublicWorkStep.deviceOutcomeText(): Int = when (state) {
    StudioPublicWorkState.PASSED -> when (kind) {
        StudioPublicWorkKind.DEVICE_OPEN -> R.string.studio_device_work_opened
        StudioPublicWorkKind.DEVICE_CLICK -> R.string.studio_device_work_clicked
        StudioPublicWorkKind.DEVICE_SET_ALARM -> R.string.studio_device_work_alarm_on
        StudioPublicWorkKind.DEVICE_CANCEL_ALARM -> R.string.studio_device_work_alarm_off
        StudioPublicWorkKind.DEVICE_ADD_EVENT -> R.string.studio_device_work_event_present
        StudioPublicWorkKind.DEVICE_CANCEL_EVENT -> R.string.studio_device_work_event_absent
        else -> R.string.studio_device_work_unknown
    }
    StudioPublicWorkState.SUBMITTED -> when (kind) {
        StudioPublicWorkKind.DEVICE_OPEN -> R.string.studio_device_work_open_handoff
        StudioPublicWorkKind.DEVICE_CLICK -> R.string.studio_device_work_tap_submitted
        else -> R.string.studio_device_work_unknown
    }
    StudioPublicWorkState.BLOCKED -> if (kind == StudioPublicWorkKind.DEVICE_CANCEL_ALARM ||
        kind == StudioPublicWorkKind.DEVICE_SET_ALARM) R.string.studio_device_work_check_alarm else R.string.studio_device_work_unknown
    StudioPublicWorkState.WAITING -> R.string.studio_device_work_waiting
    StudioPublicWorkState.RUNNING -> R.string.studio_device_work_running
    StudioPublicWorkState.FAILED -> R.string.studio_device_work_failed
    StudioPublicWorkState.CANCELLED -> R.string.studio_device_work_stopped
    StudioPublicWorkState.UNCONFIRMED, StudioPublicWorkState.OBSERVED -> R.string.studio_device_work_unknown
}
