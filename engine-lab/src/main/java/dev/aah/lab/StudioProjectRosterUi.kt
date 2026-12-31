package dev.aah.lab

import android.net.Uri

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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

internal enum class StudioPrimaryOnlyReason { ATTACHMENTS, ACCEPTANCE }

@Composable
internal fun StudioPrimaryOnlyDialog(
    project: String, reason: StudioPrimaryOnlyReason, enabled: Boolean, onClose: () -> Unit, onConfirm: () -> Unit,
) {
    val attachments = reason == StudioPrimaryOnlyReason.ATTACHMENTS
    StudioAlertDialog(
        onDismissRequest = onClose,
        title = { Text("本轮只用主工程？") },
        text = {
            Text((if (attachments) "多工程任务暂不支持附件。" else "在对话中验收需要单工程任务。") +
                "本轮仅使用「$project」，后续任务仍使用原工程清单。", Modifier.verticalScroll(rememberScrollState()))
        },
        confirmButton = {
            StudioButton(enabled = enabled, onClick = onConfirm) {
                Text(if (attachments) "仅用主工程发送" else "仅用主工程验收")
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(if (attachments) "返回编辑" else "取消") } },
    )
}

@Composable
internal fun StudioGrantRemovalDialog(removal: ProjectGrantRemoval, onClose: () -> Unit, onConfirm: () -> Unit) {
    StudioAlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (removal.workspace) "移除工作区授权？" else "移除工程授权？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val action = if (removal.workspace) {
                    "将移除工作区「${removal.name}」的授权" +
                        removal.clearedProject?.let { "，并关闭工程「$it」" }.orEmpty()
                } else "将关闭工程「${removal.name}」并移除其授权"
                Text("$action。源码和作品归档会保留。")
                val links = removal.links.affected.filter { it.secondary.isNotEmpty() }
                if (links.isNotEmpty()) {
                    Text("同步解除以下关联（主工程 → 次工程）", style = MaterialTheme.typography.titleSmall)
                    for (group in links) {
                        Text(group.primary.studioTaskLabel() + " → " + group.secondary.joinToString("、") { it.studioTaskLabel() })
                    }
                }
                if (removal.retained.isNotEmpty()) {
                    Text("保留的权限", style = MaterialTheme.typography.titleSmall)
                    removal.retained.forEach { Text(it) }
                }
            }
        },
        confirmButton = { StudioButton(destructive = true, onClick = onConfirm) { Text("移除授权") } },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } },
    )
}

// The chooser manages the current group. Frozen task details reuse this view without any
// chooser callbacks, and don't read the currently browsed project.
@Composable
internal fun StudioProjectRosterDialog(
    primaryName: String,
    secondary: List<StudioProjectRoot>,
    onClose: () -> Unit,
    onAdd: (() -> Unit)? = null,
    onRemove: ((StudioProjectRoot, Uri?) -> Unit)? = null,
    primaryOwner: Uri? = null,
    onChoosePrimary: (() -> Unit)? = null,
    editable: Boolean = true,
    choosePrimaryEnabled: Boolean = editable,
    frozen: Boolean = false,
    blockedByTask: Boolean = false,
    feedback: String = "",
    feedbackIsError: Boolean = false,
) {
    var removingRequest by remember(primaryOwner) { mutableStateOf<Pair<StudioProjectRoot, Uri?>?>(null) }
    ToolDialogFrame(if (frozen) "本次任务工程" else STUDIO_PROJECT_ROSTER, StudioSymbol.Folder, onClose) {
        LazyColumn(
            Modifier.fillMaxSize().testTag(if (frozen) "studio-frozen-projects" else "studio-project-roster"),
            contentPadding = PaddingValues(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Text(
                    if (frozen) "这是提交时锁定的工程。切换页面或更换主工程不会更改本次任务的执行目标。"
                    else "次工程可读写，操作遵循当前审批模式。新增工程只用于之后提交的任务，移除授权后旧任务也无法再访问该工程。",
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
                    ) { removingRequest = root to primaryOwner }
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
    val removing = request?.first?.let { expected -> secondary.firstOrNull { it.sameGrant(expected) } }
    if (request != null && removing != null && onRemove != null) {
        StudioAlertDialog(
            onDismissRequest = { removingRequest = null },
            title = { Text("移除次工程？") },
            text = {
                Text("仅解除「$primaryName」与「${removing.studioTaskLabel()}」的关联。其他工程组和独立目录授权不变，不会删除文件。",
                    Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                StudioButton(enabled = editable, destructive = true, onClick = {
                    removingRequest = null
                    onRemove(removing, request.second)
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

internal data class StudioProjectSummaryRow(val title: String, val detail: String, val failed: Boolean)

internal fun StudioTaskRecord.projectSummaryRows(): List<StudioProjectSummaryRow> {
    val roster = projects ?: return emptyList()
    // Requeueing preserves the last attempt number until the service claims the task.
    val current = run?.takeIf { phase != RunPhase.QUEUED && it.attempt > 0 }
    val touched = run?.touchedProjectIds.orEmpty()
    return (listOf(roster.primary) + roster.secondary).mapIndexed { index, root ->
        val role = if (index == 0) "主工程" else "次工程"
        val receipt = current?.currentCrossProjectTests(root.id)?.let(::projectTestReceipt)
        val detail = receipt?.headline ?: if (root.id in touched) "已操作 · 测试结果未确认" else "未参与"
        StudioProjectSummaryRow("$role · ${root.studioTaskLabel()}", detail,
            failed = receipt?.status == "failed" && receipt.failures > 0)
    }
}

@Composable
internal fun StudioTaskProjectSummary(record: StudioTaskRecord?) {
    val task = record ?: return
    val projects = task.projects ?: return
    val active = LocalStudioActive.current
    val rows = remember(projects, task.run?.attempt, task.phase, task.run?.evidence, task.run?.touchedProjectIds) {
        task.projectSummaryRows()
    }
    var showing by remember(task.changeId, active) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().testTag("studio-task-project-summary"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (row in rows) {
                FlowRow(
                    Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(row.title, style = MaterialTheme.typography.labelLarge,
                        maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    Text(row.detail, style = MaterialTheme.typography.bodyMedium,
                        color = if (row.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        StudioIconButton(StudioSymbol.Eye, "查看本次任务的工程", enabled = active, onClick = { showing = true })
    }
    if (showing && active) StudioProjectRosterDialog(
        projects.primary.studioTaskLabel(), projects.secondary, onClose = { showing = false }, frozen = true,
    )
}
