package dev.aah.lab

import android.content.Context
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

private const val DEVICE_ASSISTANT = "enabled-for-new-model-tasks"
private fun Context.deviceAssistantPreferences() = getSharedPreferences("studio-device-assistant", Context.MODE_PRIVATE)

// Only read on admission or in Settings; an absent preference never opts a new task in.
internal fun readNewTaskDeviceAssistant(context: Context): Boolean =
    context.deviceAssistantPreferences().all[DEVICE_ASSISTANT] == true

/** The main agent only. Keep the legacy order when opted in and do not construct personal tools when off. */
@JvmOverloads
internal fun studioMainDeviceTools(
    host: ComponentActivity,
    screen: DeviceScreenTools,
    deviceAssistant: Boolean,
    report: (String) -> Unit,
    calendarApprovals: CalendarCreateApprovals = CalendarCreateApprovals(),
    requestCalendarPermissions: suspend () -> Boolean,
): List<AgentExtensionTool> = buildList {
    addAll(TabletTools(host, report).tools())
    if (deviceAssistant) {
        addAll(DeviceAlarmTools(host).tools())
        addAll(DeviceCalendarTools(host, requestCalendarPermissions, calendarApprovals).tools())
    }
    add(DeviceBrowserTools(host).tool())
    addAll(screen.tools())
}

@Composable
internal fun StudioDeviceAssistantSettings() {
    val context = LocalContext.current
    val preferences = remember(context) { context.deviceAssistantPreferences() }
    var enabled by remember(context) { mutableStateOf(readNewTaskDeviceAssistant(context)) }
    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == DEVICE_ASSISTANT) enabled = readNewTaskDeviceAssistant(context)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        enabled = readNewTaskDeviceAssistant(context)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    Text(stringResource(R.string.studio_device_assistant_explanation), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(
        Modifier.fillMaxWidth().studioToggleRow(enabled, enabled = true, role = Role.Switch) { selected ->
            preferences.edit().putBoolean(DEVICE_ASSISTANT, selected).apply()
        }.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.studio_device_assistant_toggle), Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall)
        Switch(checked = enabled, onCheckedChange = null)
    }
    Text(stringResource(R.string.studio_device_assistant_scope), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}
