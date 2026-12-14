package dev.aah.lab

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
        ApprovalMode.REQUEST -> "发送任务前确认。读取授权文件、修改、构建和联网等操作逐项询问。"
        ApprovalMode.AUTO -> "自动读取授权文件、初始化工程。修改、构建、联网和操作设备仍需确认。"
        ApprovalMode.FULL -> "跳过常规审批，可直接清空文件、运行工程脚本、联网和操作设备。调用 MCP 工具仍须逐次确认。"
    }

@Composable
internal fun StudioApprovalSettings(mode: ApprovalMode, editable: Boolean, onSave: (ApprovalMode) -> Unit, onClose: () -> Unit) {
    var selected by rememberSaveable(mode) { mutableStateOf(mode) }
    val colors = MaterialTheme.colorScheme
    val selectingFullPermissions = selected == ApprovalMode.FULL && selected != mode
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (option in ApprovalMode.entries) {
            val active = selected == option
            val full = option == ApprovalMode.FULL
            val background by animateColorAsState(
                when {
                    !active -> Color.Transparent
                    full -> colors.errorContainer
                    else -> colors.primaryContainer
                },
                label = "Approval option background",
            )
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium)
                    .background(background)
                    .selectable(active, enabled = editable, role = Role.RadioButton) { selected = option }
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(active, onClick = null, enabled = editable,
                    colors = RadioButtonDefaults.colors(selectedColor = if (full) colors.error else colors.primary))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(option.studioTitle, style = MaterialTheme.typography.titleMedium,
                        color = if (full) colors.error else colors.onSurface)
                    Text(option.details, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
        }
    }
    Text(
        if (selected == ApprovalMode.FULL) "仅限已授权范围。系统权限仍需单独授予，验收截图和外发截图仍需确认。"
        else "请求审批和自动审批都会拦截清空已有文件、点击已识别的危险控件等操作。",
        Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
    )
    if (editable) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            TextButton(onClick = onClose) { Text("取消") }
            Button(
                enabled = selected != mode,
                onClick = { onSave(selected) },
                colors = if (selectingFullPermissions) {
                    ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError)
                } else ButtonDefaults.buttonColors(),
            ) {
                Text(if (selectingFullPermissions) "启用完全权限" else "保存")
            }
        }
    } else {
        Text("任务结束后可更改审批模式。", Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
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
    var invalid by remember(prompt) { mutableStateOf(false) }
    val dangerous = prompt.acceptsClickLabel && label.isNotBlank() && ToolApprovalPolicy.isDangerousUiLabel(label)
    val confirm = when {
        !prompt.acceptsClickLabel -> "允许"
        label.isBlank() -> "仅观察"
        else -> "允许点击"
    }
    AlertDialog(
        onDismissRequest = onDeny,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(prompt.title, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(prompt.message, style = MaterialTheme.typography.bodyMedium)
                if (prompt.details.isNotEmpty()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            prompt.details.forEach { detail ->
                                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                            }
                        }
                    }
                }
                if (prompt.acceptsClickLabel) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = {
                            invalid = it.length > 160 || it.any(Char::isISOControl)
                            if (!invalid) label = it
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("完整控件标签") },
                        supportingText = {
                            Text(when {
                                invalid -> "请填写 160 个字符以内的单行标签。"
                                dangerous -> "当前审批模式会拦截这类点击。"
                                else -> "留空时只观察，不点击。"
                            })
                        },
                        isError = dangerous || invalid,
                    )
                }
            }
        },
        confirmButton = {
            Button(enabled = !dangerous && !invalid, onClick = { onAllow(label.takeIf { it.isNotBlank() }) }) {
                Text(confirm)
            }
        },
        dismissButton = { TextButton(onClick = onDeny) { Text("拒绝") } },
    )
}
