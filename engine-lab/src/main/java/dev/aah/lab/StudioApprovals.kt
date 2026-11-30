package dev.aah.lab

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal val ApprovalMode.studioTitle: String
    get() = when (this) {
        ApprovalMode.REQUEST -> "请求审批"
        ApprovalMode.AUTO -> "自动审批"
        ApprovalMode.FULL -> "完全权限"
    }

private val ApprovalMode.details: String
    get() = when (this) {
        ApprovalMode.REQUEST -> "每次模型任务开始前确认。读取已授权的工程或文件、修改及构建等操作会按项询问。"
        ApprovalMode.AUTO -> "自动通过常规读取和工程初始化。修改文件、编译构建及打开系统显示设置仍需确认。"
        ApprovalMode.FULL -> "风险最高。跳过应用内审批，工具仍限于已授权的范围。Android 的文件、安装和无障碍授权仍按原流程获取。"
    }

@Composable
internal fun StudioApprovalSettings(mode: ApprovalMode, editable: Boolean, onSave: (ApprovalMode) -> Unit, onClose: () -> Unit) {
    var selected by remember(mode) { mutableStateOf(mode) }
    val colors = MaterialTheme.colorScheme
    val selectingFullPermissions = selected == ApprovalMode.FULL && selected != mode
    AlertDialog(
        onDismissRequest = onClose,
        icon = { StudioMark(StudioSymbol.Shield, tint = colors.primary) },
        title = { Text("工具审批") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (option in ApprovalMode.entries) {
                        val active = selected == option
                        val background by animateColorAsState(
                            when {
                                !active -> Color.Transparent
                                option == ApprovalMode.FULL -> colors.errorContainer
                                else -> colors.secondaryContainer
                            },
                            label = "Approval option background",
                        )
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium)
                                .background(background)
                                .selectable(active, enabled = editable, role = Role.RadioButton) { selected = option }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(active, onClick = null, enabled = editable)
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(option.studioTitle, style = MaterialTheme.typography.titleSmall,
                                    color = if (option == ApprovalMode.FULL) colors.error else colors.onSurface)
                                Text(option.details, style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
                ToolNotice(
                    "前两档会拦截已识别的危险操作，例如清空已有文件和点击危险控件，即使确认也会阻止执行。",
                )
                if (!editable) Text("任务结束后可更改审批模式。", style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            }
        },
        confirmButton = {
            Button(
                enabled = editable && selected != mode,
                onClick = { onSave(selected) },
                colors = if (selectingFullPermissions) {
                    ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError)
                } else ButtonDefaults.buttonColors(),
            ) {
                Text(if (selectingFullPermissions) "启用完全权限" else "保存")
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(if (editable) "取消" else "关闭") } },
    )
}

internal data class StudioApprovalPrompt(
    val title: String,
    val message: String,
    val details: List<String> = emptyList(),
    val acceptsClickLabel: Boolean = false,
)

@Composable
internal fun StudioApprovalDialog(prompt: StudioApprovalPrompt, onAllow: (String?) -> Unit, onDeny: () -> Unit) {
    var label by remember(prompt) { mutableStateOf("") }
    val dangerous = prompt.acceptsClickLabel && label.isNotBlank() && ToolApprovalPolicy.isDangerousUiLabel(label)
    AlertDialog(
        onDismissRequest = onDeny,
        icon = { StudioMark(StudioSymbol.Shield, tint = MaterialTheme.colorScheme.primary) },
        title = { Text(prompt.title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(prompt.message)
                if (prompt.details.isNotEmpty()) ToolNotice(prompt.details.joinToString("\n"))
                if (prompt.acceptsClickLabel) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = { if (it.length <= 160 && it.none(Char::isISOControl)) label = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("完整控件标签") },
                        supportingText = { Text(if (dangerous) "当前审批模式会拦截这类点击。" else "留空时只观察，不点击。") },
                        isError = dangerous,
                    )
                }
            }
        },
        confirmButton = {
            Button(enabled = !dangerous, onClick = { onAllow(label.takeIf { it.isNotBlank() }) }) {
                ToolButtonLabel(StudioSymbol.Check, "允许")
            }
        },
        dismissButton = { TextButton(onClick = onDeny) { Text("拒绝") } },
    )
}
