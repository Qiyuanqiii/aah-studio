package dev.aah.lab

import android.net.Uri

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal const val STUDIO_PROJECT_ROSTER = "任务工程"
internal const val STUDIO_ADD_SECONDARY = "添加次工程"

internal fun studioTaskProjectLabel(name: String, id: String?): String =
    if (id.isNullOrBlank()) name else "$name · ${id.takeLast(8)}"

internal fun StudioProjectRoot.studioTaskLabel() = studioTaskProjectLabel(name, id)

// The chooser manages the current group. Frozen task details reuse this view without any
// chooser callbacks, and don't read the currently browsed project.
@Composable
internal fun StudioProjectRosterDialog(
    primaryName: String,
    secondary: List<StudioProjectRoot>,
    onClose: () -> Unit,
    onAdd: (() -> Unit)? = null,
    onRemove: ((String, Uri?) -> Unit)? = null,
    primaryOwner: Uri? = null,
    onChoosePrimary: (() -> Unit)? = null,
    editable: Boolean = true,
    choosePrimaryEnabled: Boolean = editable,
    frozen: Boolean = false,
    blockedByTask: Boolean = false,
    feedback: String = "",
    feedbackIsError: Boolean = false,
) {
    var removingRequest by remember { mutableStateOf<Pair<String, Uri?>?>(null) }
    ToolDialogFrame(if (frozen) "本次任务工程" else STUDIO_PROJECT_ROSTER, StudioSymbol.Folder, onClose) {
        LazyColumn(
            Modifier.fillMaxSize().testTag(if (frozen) "studio-frozen-projects" else "studio-project-roster"),
            contentPadding = PaddingValues(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Text(
                    if (frozen) "这是提交时锁定的工程。切换页面或更换主工程不会更改本次任务的执行目标。"
                    else "次工程由你逐个选择，可读写。每个执行步骤都显示目标工程；写入等操作遵循当前审批模式。此处的变更只用于之后提交的任务。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (feedback.isNotBlank()) item { ToolNotice(feedback, error = feedbackIsError) }
            if (!frozen && blockedByTask) item {
                Text("未结束的任务使用提交时的工程清单；结束后可更改次工程。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item {
                StudioRosterSection("主工程")
                ToolRow(primaryName.ifBlank { "尚未选择主工程" }, StudioSymbol.FolderOpen, null,
                    supporting = "单工程任务使用主工程；多工程任务每一步都要明确选择目标")
                if (onChoosePrimary != null) StudioToolAction(StudioSymbol.FolderOpen, "更换主工程", choosePrimaryEnabled,
                    action = onChoosePrimary)
                HorizontalDivider()
                StudioRosterSection("次工程")
                if (secondary.isEmpty()) {
                    Text("还没有次工程", Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(secondary, key = StudioProjectRoot::id) { root ->
                Column(Modifier.fillMaxWidth().testTag("studio-secondary-${root.id}")) {
                    ToolRow(root.studioTaskLabel(), StudioSymbol.Folder, null,
                        supporting = if (frozen) "提交时已授权 · 依本任务审批模式" else "可写 · 按当前审批模式")
                    if (onRemove != null) StudioToolAction(
                        StudioSymbol.Unlink, "移除次工程 ${root.studioTaskLabel()}", editable,
                    ) { removingRequest = root.id to primaryOwner }
                }
            }
            if (onAdd != null) item {
                FilledTonalButton(onClick = onAdd, enabled = editable, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    ToolButtonLabel(StudioSymbol.Plus, STUDIO_ADD_SECONDARY)
                }
            }
        }
    }
    val request = removingRequest
    val removing = secondary.firstOrNull { it.id == request?.first }
    if (request != null && removing != null && onRemove != null) {
        AlertDialog(
            onDismissRequest = { removingRequest = null },
            title = { Text("移除次工程？") },
            text = { Text("「${removing.studioTaskLabel()}」将从这个主工程的授权清单中移除。不会删除文件。") },
            confirmButton = {
                StudioButton(enabled = editable, destructive = true, onClick = {
                    removingRequest = null
                    onRemove(removing.id, request.second)
                }) { Text("确认移除") }
            },
            dismissButton = { TextButton(onClick = { removingRequest = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun StudioRosterSection(label: String) {
    Text(label, Modifier.padding(start = 10.dp, top = 7.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall)
}

@Composable
internal fun StudioTaskProjectSummary(record: StudioTaskRecord?) {
    val task = record ?: return
    val projects = task.projects ?: return
    val active = LocalStudioActive.current
    val involvedIds = task.run?.touchedProjectIds.orEmpty()
    val involved = (listOf(projects.primary) + projects.secondary)
        .filter { it.id in involvedIds }.joinToString("、") { it.studioTaskLabel() }
    var showing by remember(task.changeId, active) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().testTag("studio-task-project-summary"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StudioMark(StudioSymbol.Folder, Modifier.size(17.dp), MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("主工程 · ${projects.primary.studioTaskLabel()}", style = MaterialTheme.typography.labelLarge,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (projects.secondary.isNotEmpty()) Text(
                "次工程 · " + projects.secondary.joinToString("、") { it.studioTaskLabel() },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (involved.isNotEmpty()) Text("步骤涉及 · $involved", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        StudioIconButton(StudioSymbol.Eye, "查看本次任务的工程", enabled = active, onClick = { showing = true })
    }
    if (showing && active) StudioProjectRosterDialog(
        projects.primary.studioTaskLabel(), projects.secondary, onClose = { showing = false }, frozen = true,
    )
}
