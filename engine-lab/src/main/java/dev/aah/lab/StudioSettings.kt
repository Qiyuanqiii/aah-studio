package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioSettings(
    current: ProviderSettings?, approvalMode: ApprovalMode, editable: Boolean, saveApproval: (ApprovalMode) -> Unit,
    openExtensions: () -> Unit, dismiss: () -> Unit, save: (ProviderSettings) -> Unit,
) {
    var base by remember { mutableStateOf(current?.base ?: ProviderSettings.DEFAULT_BASE) }
    var model by remember { mutableStateOf(current?.model ?: ProviderSettings.DEFAULT_MODEL) }
    var key by remember { mutableStateOf("") }
    var reasoningOverride by remember { mutableStateOf<ModelReasoningEffort?>(null) }
    var outputOverride by remember { mutableStateOf<String?>(null) }
    var choosingReasoning by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var showLicense by rememberSaveable { mutableStateOf(false) }
    var showApprovals by rememberSaveable { mutableStateOf(false) }
    val address = base.trim().trimEnd('/')
    val saved = current?.takeIf { it.base.trimEnd('/') == address }
    val reasoningEffort = reasoningOverride ?: saved?.reasoningEffort ?: ProviderSettings.defaultReasoningEffort(address)
    val savedOrDefaultTokens = if (saved == null) ProviderSettings.defaultMaxOutputTokens(address) else saved.maxOutputTokens
    val outputTokens = outputOverride ?: savedOrDefaultTokens?.toString().orEmpty()
    if (showApprovals) {
        StudioApprovalSettings(approvalMode, editable, onSave = { saveApproval(it); showApprovals = false },
            onClose = { showApprovals = false })
        return
    }
    if (showLicense) {
        StudioFontLicense(onDismiss = { showLicense = false })
        return
    }
    val colors = MaterialTheme.colorScheme
    val fieldShape = MaterialTheme.shapes.medium
    val fieldColors = OutlinedTextFieldDefaults.colors(
        unfocusedBorderColor = colors.outlineVariant,
        unfocusedContainerColor = colors.surfaceContainerLowest,
        focusedContainerColor = colors.surfaceContainerLowest,
    )
    ToolDialogFrame("模型设置", StudioSymbol.Settings, dismiss, fullScreen = true) {
        Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 620.dp).fillMaxHeight()) {
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("模型连接", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(base, { base = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Base URL") },
                    leadingIcon = { StudioMark(StudioSymbol.Link, Modifier.size(20.dp)) }, singleLine = true, enabled = editable,
                    shape = fieldShape, colors = fieldColors,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(model, { model = it }, modifier = Modifier.fillMaxWidth(), label = { Text("模型") },
                    leadingIcon = { StudioMark(StudioSymbol.Layers, Modifier.size(20.dp)) }, singleLine = true, enabled = editable,
                    shape = fieldShape, colors = fieldColors)
                OutlinedTextField(key, { key = it }, modifier = Modifier.fillMaxWidth(), label = { Text("API Key") },
                    leadingIcon = { StudioMark(StudioSymbol.Key, Modifier.size(20.dp)) }, singleLine = true, enabled = editable,
                    placeholder = { if (current != null) Text("留空沿用此地址的密钥") },
                    shape = fieldShape, colors = fieldColors,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation())
                HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
                Text("推理", style = MaterialTheme.typography.titleMedium)
                Box {
                    ToolRow("思考强度", StudioSymbol.Layers, onClick = { choosingReasoning = true },
                        supporting = reasoningEffort.studioLabel, enabled = editable)
                    DropdownMenu(choosingReasoning && editable, onDismissRequest = { choosingReasoning = false },
                        shape = MaterialTheme.shapes.large, containerColor = colors.surface) {
                        ModelReasoningEffort.entries.forEach { effort ->
                            DropdownMenuItem(
                                text = { Text(effort.studioLabel) },
                                onClick = {
                                    reasoningOverride = effort
                                    choosingReasoning = false
                                },
                            )
                        }
                    }
                }
                OutlinedTextField(outputTokens, { outputOverride = it }, modifier = Modifier.fillMaxWidth(),
                    label = { Text("单次输出 token") }, placeholder = { Text("留空跟随模型") }, singleLine = true,
                    enabled = editable, shape = fieldShape, colors = fieldColors,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
                Text("工具与外观", style = MaterialTheme.typography.titleMedium)
                Surface(Modifier.fillMaxWidth().padding(top = 4.dp), shape = MaterialTheme.shapes.large,
                    color = colors.surfaceContainerLow) {
                    Column(Modifier.padding(4.dp)) {
                        ToolRow("工具审批", StudioSymbol.Shield, onClick = { showApprovals = true },
                            supporting = approvalMode.studioTitle)
                        if (editable) ToolRow("联网与工具", StudioSymbol.Link, onClick = openExtensions)
                        ToolRow("界面字体", StudioSymbol.Palette, onClick = { showLicense = true },
                            supporting = "OPPO Sans 4.0")
                    }
                }
            }
            if (error.isNotBlank()) ToolNotice(error, error = true)
            HorizontalDivider(color = colors.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = dismiss) { Text("取消") }
                Spacer(Modifier.width(10.dp))
                Button(enabled = editable, shape = MaterialTheme.shapes.medium, onClick = {
                    try {
                        val secret = key.trim().ifBlank { saved?.key.orEmpty() }
                        val tokens = outputTokens.trim().takeIf(String::isNotEmpty)?.let {
                            requireNotNull(it.toIntOrNull()?.takeIf { count -> count > 0 }) { "单次输出 token 须为正整数，或留空" }
                        }
                        save(ProviderSettings(address, model.trim(), secret, reasoningEffort, tokens))
                        key = ""
                    } catch (e: Exception) { error = e.message ?: "无法保存设置" }
                }) { Text("保存") }
            }
        }
    }
}

private val ModelReasoningEffort.studioLabel: String get() = when (this) {
    ModelReasoningEffort.DEFAULT -> "跟随模型"
    ModelReasoningEffort.OFF -> "关闭"
    ModelReasoningEffort.LOW -> "低"
    ModelReasoningEffort.HIGH -> "高"
    ModelReasoningEffort.MAX -> "最高"
}
