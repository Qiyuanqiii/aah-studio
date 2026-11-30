package dev.aah.lab

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
internal fun GuiVerificationControls(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val service by GuiVerificationService.connected.collectAsState()
    var settingsUnavailable by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val statusColor by animateColorAsState(when {
        settingsUnavailable -> colors.error
        service != null -> colors.tertiary
        else -> colors.onSurfaceVariant
    }, label = "GUI verification status")
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StudioMark(
            if (settingsUnavailable) StudioSymbol.Warning else StudioSymbol.Eye,
            Modifier.size(18.dp), statusColor,
        )
        Text(
            when {
                settingsUnavailable -> "无法打开无障碍设置"
                service != null -> "界面验收服务已连接"
                else -> "界面验收服务未连接"
            },
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = statusColor,
        )
        TextButton(onClick = {
            try {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                settingsUnavailable = false
            } catch (_: ActivityNotFoundException) {
                settingsUnavailable = true
            }
        }) { ToolButtonLabel(StudioSymbol.Settings, "无障碍设置") }
    }
}
