package dev.aah.lab

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun StudioConversationExportDialog(
    scope: StudioTaskScope, store: StudioTaskStore, session: StudioTaskSummary, onDismiss: () -> Unit,
) = key(session.sessionId) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var format by rememberSaveable { mutableStateOf(StudioExportFormat.MARKDOWN) }
    var export by remember(store, scope) { mutableStateOf<StudioConversationExport?>(null) }
    var error by remember { mutableStateOf("") }
    var destination by rememberSaveable { mutableStateOf<Uri?>(null) }
    var expectedRevision by rememberSaveable { mutableStateOf<String?>(null) }
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(format.mime)) { uri ->
        if (uri == null) expectedRevision = null else destination = uri
    }
    val busy = expectedRevision != null
    LaunchedEffect(store, scope, session.sessionId, destination) {
        val uri = destination
        if (uri == null && export != null) return@LaunchedEffect
        // Recheck the confirmed preview before opening (and truncating) the selected file.
        val current = try {
            withContext(Dispatchers.IO) { store.conversationExport(scope, session) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            error = "无法读取完整对话，请返回列表后重试。"
            export = null
            destination = null
            expectedRevision = null
            return@LaunchedEffect
        }
        export = current
        if (uri == null) return@LaunchedEffect
        var destinationMayHaveChanged = false
        try {
            if (expectedRevision != current.revision) {
                error = "对话已更新，未写入内容。请确认后重新导出。"
                return@LaunchedEffect
            }
            withContext(Dispatchers.IO) {
                require(uri.scheme == "content")
                writeVerifiedConversation(context.cacheDir, { current.writeTo(it, format) }) {
                    destinationMayHaveChanged = true
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt"))
                }
            }
            Toast.makeText(context, "已导出 ${current.turns} 轮对话", Toast.LENGTH_SHORT).show()
            onDismiss()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            error = if (destinationMayHaveChanged) "保存失败，文件可能不完整。请重新导出或更换位置。"
                else "无法准备完整对话，未写入所选文件。请重新确认后导出。"
        }
        finally {
            destination = null
            expectedRevision = null
        }
    }

    val plan = export
    val name = plan?.let { conversationFileName(it.title, format) }
    StudioAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("导出对话") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (plan != null) {
                    Text(plan.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("${plan.turns} 轮对话  ·  ${studioTime(plan.updatedAtMillis)}",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if ((plan == null && error.isEmpty()) || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (option in StudioExportFormat.entries) {
                        val selected = format == option
                        Surface(shape = MaterialTheme.shapes.medium,
                            color = if (selected) colors.primaryContainer else colors.surface,
                            contentColor = if (selected) colors.onPrimaryContainer else colors.onSurface,
                            border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant)) {
                            Row(Modifier.fillMaxWidth().selectable(selected, !busy, Role.RadioButton) { format = option }
                                .padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                StudioMark(if (option == StudioExportFormat.MARKDOWN) StudioSymbol.Code else StudioSymbol.File,
                                    Modifier.size(20.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(option.label + "  ." + option.extension, style = MaterialTheme.typography.labelLarge)
                                    Text(if (option == StudioExportFormat.MARKDOWN) "保留标题与代码块" else "适合记事本阅读",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                                RadioButton(selected, onClick = null, enabled = !busy)
                            }
                        }
                    }
                }
                if (name != null) Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("仅导出已保存的问答，不含草稿、附件和工具日志。分享前请检查敏感内容。",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (plan != null && plan.missingReplies > 0) {
                    Text("其中 ${plan.missingReplies} 轮没有已保存的回复，将标注任务状态。", style = MaterialTheme.typography.bodySmall)
                }
                if (error.isNotEmpty()) Text(error, color = colors.error)
            }
        },
        confirmButton = {
            Button(enabled = !busy && plan != null, onClick = {
                if (plan == null || name == null) return@Button
                error = ""
                expectedRevision = plan.revision
                try { chooser.launch(name) }
                catch (_: android.content.ActivityNotFoundException) {
                    expectedRevision = null
                    error = "未找到系统文件选择器。"
                }
            }) { Text("选择保存位置") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } },
    )
}
