package dev.aah.lab

import android.content.ContentResolver
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun StudioPromptTransferDialog(
    current: List<StudioSavedPrompt>, saving: Boolean, saveError: String,
    onBack: () -> Unit, onImport: (List<StudioSavedPrompt>) -> Unit,
) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<PromptImport?>(null) }
    var pending by remember { mutableStateOf<ByteArray?>(null) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val busy = working || saving
    val incoming = preview
    val rows = incoming?.additions ?: current
    var selected by remember(incoming) { mutableStateOf(emptySet<String>()) }

    fun runTransfer(failure: String, action: suspend () -> Unit) {
        working = true
        error = ""
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: PromptFileError) { error = e.message ?: failure }
            catch (_: Exception) { error = failure }
            finally { working = false }
        }
    }

    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        preview = null
        runTransfer("无法读取文件，请选择有效的 AAH 提示词 JSON 文件。") {
            preview = withContext(Dispatchers.IO) {
                require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                checkNotNull(resolver.openInputStream(uri)).use { importPrompts(it, current) }
            }
        }
    }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        val bytes = pending
        pending = null
        if (uri == null) return@rememberLauncherForActivityResult
        if (bytes == null) {
            error = "导出已中断，请重新勾选。"
            return@rememberLauncherForActivityResult
        }
        runTransfer("无法保存文件，请检查剩余空间或更换保存位置。") {
            withContext(Dispatchers.IO) {
                require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
            }
            Toast.makeText(context, "已导出 ${selected.size} 条提示词", Toast.LENGTH_SHORT).show()
            onBack()
        }
    }

    ToolDialogFrame(if (incoming == null) "导入导出提示词" else "预览导入",
        StudioSymbol.Files, onDismiss = onBack, onBack = onBack, busy = busy,
        dismissEnabled = !busy, backEnabled = !busy, onRequestDismiss = { if (!busy) onBack() }) {
        val colors = MaterialTheme.colorScheme
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (incoming == null) "勾选下方提示词导出，或从 JSON 文件导入。"
                else "可新增 ${rows.size} 条，已跳过 ${incoming.skipped} 条重复项。不会覆盖原收藏。",
                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            StudioToolAction(StudioSymbol.FolderOpen, if (incoming == null) "从文件导入" else "重新选文件", !busy) {
                runTransfer("无法打开系统文件选择器。") {
                    open.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                }
            }
        }
        val message = error.ifBlank { saveError }
        if (message.isNotEmpty()) Text(message, color = colors.error, style = MaterialTheme.typography.bodySmall)
        if (rows.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(if (incoming == null) "暂无可导出的提示词" else "所有提示词都已收藏，无需导入。")
            }
        } else {
            key(incoming) {
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 6.dp)) {
                    items(rows, key = { it.id }) { item ->
                        PromptTransferRow(item, item.id in selected, !busy) {
                            selected = if (it) selected + item.id else selected - item.id
                        }
                    }
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            Text(if (incoming == null) "JSON 文件为明文，请确认所选内容不含敏感信息。"
                else "请核对正文后再导入。导入不会发送消息。",
                Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                val all = selected.size == rows.size
                TextButton(enabled = !busy, onClick = {
                    selected = if (all) emptySet() else rows.mapTo(mutableSetOf()) { it.id }
                }) { Text(if (all) "取消全选" else "全选") }
                Text("${selected.size} / ${rows.size}", style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.weight(1f))
                StudioButton(enabled = !busy && selected.isNotEmpty(), onClick = {
                    val chosen = rows.filter { it.id in selected }
                    if (incoming != null) onImport(chosen)
                    else runTransfer("无法导出，请重试或检查系统文件选择器。") {
                        pending = withContext(Dispatchers.IO) { exportPrompts(chosen) }
                        create.launch("AAH-prompts.json")
                    }
                }) { Text(if (incoming == null) "导出 JSON" else "确认导入") }
            }
        }
    }
}

@Composable
private fun PromptTransferRow(item: StudioSavedPrompt, checked: Boolean, enabled: Boolean, onToggle: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.large,
        color = if (checked) colors.secondaryContainer else colors.surfaceContainerLow,
        border = BorderStroke(1.dp, if (checked) colors.primary else colors.outlineVariant)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).toggleable(checked, enabled, Role.Checkbox, onValueChange = onToggle)
                .padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Checkbox(checked, onCheckedChange = null, enabled = enabled)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (item.starred) StudioMark(StudioSymbol.StarFilled, Modifier.size(16.dp), colors.primary, "星标")
                        Text(item.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                            maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                        if (item.category.isNotEmpty()) Text(item.category, Modifier.widthIn(max = 90.dp),
                            color = colors.primary, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(item.body, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                }
            }
            StudioIconButton(if (expanded) StudioSymbol.Close else StudioSymbol.Eye,
                (if (expanded) "收起" else "查看全文") + " · " + item.title, onClick = { expanded = !expanded })
        }
    }
}
