package dev.aah.lab

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioSettings(
    current: ProviderSettings?, approvalMode: ApprovalMode, editable: Boolean, saveApproval: (ApprovalMode) -> Unit,
    dismiss: () -> Unit, save: (ProviderSettings) -> Unit,
) {
    var base by remember { mutableStateOf(current?.base ?: "https://api.deepseek.com") }
    var model by remember { mutableStateOf(current?.model ?: "deepseek-flash") }
    var key by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var showLicense by rememberSaveable { mutableStateOf(false) }
    var showApprovals by rememberSaveable { mutableStateOf(false) }
    if (showApprovals) {
        StudioApprovalSettings(approvalMode, editable, onSave = { saveApproval(it); showApprovals = false },
            onClose = { showApprovals = false })
        return
    }
    if (showLicense) {
        StudioFontLicense(onDismiss = { showLicense = false })
        return
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("模型设置") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(base, { base = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Base URL") },
                leadingIcon = { StudioMark(StudioSymbol.Link, Modifier.size(20.dp)) }, singleLine = true, enabled = editable,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(model, { model = it }, modifier = Modifier.fillMaxWidth(), label = { Text("模型") },
                leadingIcon = { StudioMark(StudioSymbol.Layers, Modifier.size(20.dp)) }, singleLine = true, enabled = editable)
            OutlinedTextField(key, { key = it }, modifier = Modifier.fillMaxWidth(), label = { Text("API Key") },
                leadingIcon = { StudioMark(StudioSymbol.Key, Modifier.size(20.dp)) }, singleLine = true, enabled = editable,
                placeholder = { if (current != null) Text("留空沿用此地址的密钥") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation())
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            HorizontalDivider(Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
            SettingLink(StudioSymbol.Shield, "工具审批", approvalMode.studioTitle) { showApprovals = true }
            SettingLink(StudioSymbol.Palette, "界面字体", "OPPO Sans 4.0") { showLicense = true }
        }
    }, confirmButton = {
        Button(enabled = editable, onClick = {
            try {
                val address = base.trim().trimEnd('/')
                val secret = key.trim().ifBlank { current?.takeIf { it.base.trimEnd('/') == address }?.key.orEmpty() }
                save(ProviderSettings(address, model.trim(), secret))
                key = ""
            } catch (e: Exception) { error = e.message ?: "无法保存设置" }
        }) { Text("保存") }
    }, dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable
private fun SettingLink(symbol: StudioSymbol, name: String, value: String, open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        StudioMark(symbol, Modifier.size(20.dp), MaterialTheme.colorScheme.primary)
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        StudioMark(StudioSymbol.Chevron, Modifier.size(16.dp))
    }
}
