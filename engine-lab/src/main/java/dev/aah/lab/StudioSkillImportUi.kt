package dev.aah.lab

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.util.UUID

private object PickSkill : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

@Composable
internal fun rememberStudioSkillPicker(
    queue: StudioQueue,
    journal: ProjectChangeJournal,
    writable: Boolean,
    onChanged: () -> Unit,
    onReview: (String) -> Unit,
    report: (String) -> Unit,
): () -> Unit {
    val project = queue.project
    val target = project.uri
    var pickingFor by rememberSaveable { mutableStateOf<Uri?>(null) }
    // Do not persist the document grant, the untrusted preview, or an import confirmation.
    var selected by remember(target) { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(PickSkill) { uri ->
        val requested = pickingFor
        pickingFor = null
        when {
            uri == null -> Unit
            requested == null || requested != project.uri -> report("工程已切换，请重新选择技能")
            uri.scheme != ContentResolver.SCHEME_CONTENT -> report("请从系统文件选择器选择本地技能")
            else -> selected = uri
        }
    }
    val choose: () -> Unit = {
        if (!writable || queue.projectReserved(target?.toString())) {
            report("任务占用工程，暂时无法导入技能")
        } else if (target != null && target == project.uri && pickingFor == null) {
            pickingFor = target
            try {
                // Providers do not agree on a MIME type for .md and .skill files.
                picker.launch(arrayOf("*/*"))
            } catch (_: ActivityNotFoundException) {
                pickingFor = null
                report("未找到系统文件选择器")
            }
        }
    }
    val source = selected
    if (target != null && source != null) key(target, source) {
        StudioSkillImportDialog(target, project.name, source, journal, queue, writable, onChanged,
            onReview = { selected = null; onReview(it) },
            onRetry = { selected = null; choose() },
            onClose = { selected = null })
    }
    return choose
}

@Composable
private fun StudioSkillImportDialog(
    target: Uri, projectName: String, source: Uri, journal: ProjectChangeJournal, queue: StudioQueue, writable: Boolean,
    onChanged: () -> Unit, onReview: (String) -> Unit, onRetry: () -> Unit, onClose: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<StudioSkillImport?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var receipt by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(target, source) {
        try {
            preview = runInterruptible(Dispatchers.IO) {
                val input = context.contentResolver.openInputStream(source)
                    ?: throw ProjectAccessException("无法打开所选技能文件")
                val skill = input.use { StudioSkillImport.read(it, context.cacheDir) }
                AndroidProjectTree(context, target).checkSkillImport(skill)
                skill
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            error = when (failure) {
                is IllegalArgumentException, is ProjectAccessException -> failure.message ?: "无法预览技能"
                else -> "无法读取所选文件，请重新选择本地 SKILL.md 或 ZIP 压缩包"
            }
        }
    }
    val skill = preview
    val failure = error
    val id = receipt
    fun confirm() {
        if (skill == null || !writable || saving || receipt != null || error != null) return
        saving = true
        scope.launch {
            try {
                receipt = runInterruptible(Dispatchers.IO) {
                    queue.withSelectedProjectWrite(target) {
                        val changeId = "skill-" + UUID.randomUUID()
                        val edit = journal.edit(ProjectChangeJournal.projectKey(target), changeId, "导入技能 · " + skill.name)
                        AndroidProjectTree(context, target, edit).importStudioSkill(skill)
                        changeId
                    }
                }
                onChanged()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (problem: Exception) {
                error = (problem as? ProjectAccessException)?.message ?: "技能导入未完成，请在「变更审阅」核对工程"
            } finally { saving = false }
        }
    }
    ToolDialogFrame(
        title = when {
            id != null -> "已导入技能"
            failure != null -> "无法导入技能"
            else -> "预览工程技能"
        },
        symbol = StudioSymbol.Download, onDismiss = { if (!saving) onClose() },
        dismissEnabled = !saving, busy = saving || (skill == null && failure == null),
    ) {
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when {
                failure != null -> item { ToolNotice(failure, error = true) }
                id != null && skill != null -> item {
                    Text(skill.name, style = MaterialTheme.typography.titleMedium)
                    Text(skill.path, style = MaterialTheme.typography.bodyMedium)
                    Text("助手可在本工程中按需读取。稍后也可在「变更审阅」中撤销这次导入。")
                }
                skill != null -> {
                    item {
                        Text(skill.name, style = MaterialTheme.typography.titleLarge)
                        Text("目标工程：" + projectName.ifBlank { "当前工程" })
                        Text(skill.path + " · " + skill.byteCount + " 字节", style = MaterialTheme.typography.bodySmall)
                    }
                    item {
                        ToolNotice("仅保存这一份 SKILL.md。助手可按需读取，文件内容不能授权操作，也不会自动执行脚本。" +
                            if (skill.skippedFiles > 0) "\n压缩包中的其余 " + skill.skippedFiles + " 个文件不会导入。" else "")
                    }
                    if (!writable) item { ToolNotice("工程暂时忙碌，请稍后确认。", error = true) }
                    item { Text("文件中的说明", style = MaterialTheme.typography.titleSmall) }
                    item { Text(skill.description, style = MaterialTheme.typography.bodyMedium) }
                    item { Text("原文预览", style = MaterialTheme.typography.titleSmall) }
                    items(skill.pages) { ToolCodeBlock(it) }
                }
                else -> item { Text("正在读取技能…") }
            }
        }
        HorizontalDivider()
        FlowRow(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onClose, enabled = !saving) { Text(if (id == null) "取消" else "完成") }
            when {
                failure != null -> StudioButton(onClick = onRetry) { Text("重选文件") }
                id != null -> StudioButton(onClick = { onReview(id) }) { Text("查看或撤销") }
                skill != null -> StudioButton(onClick = ::confirm, enabled = writable && !saving) { Text("确认导入") }
            }
        }
    }
}
