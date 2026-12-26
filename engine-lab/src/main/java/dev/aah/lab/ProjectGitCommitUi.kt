package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** One scrolling list for the details and every path, including on short landscape screens. */
@Composable
internal fun GitCommitPromptBody(
    review: GitCommitReview,
    selection: MutableMap<String, GitCommitSource>,
    content: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    val files = review.plan.files
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(max = 640.dp)) {
        val compact = maxHeight < 190.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val buttons: @Composable () -> Unit = {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                actions()
            }
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LazyColumn(Modifier.weight(1f, fill = false).testTag("studio-git-commit-files"),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        content()
                        HorizontalDivider()
                        Text("可提交 ${review.available} 个文件 · 已排除 ${files.size - review.available} 个",
                            style = MaterialTheme.typography.titleSmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (review.staged.isNotEmpty()) TextButton(onClick = {
                                selection.clear()
                                selection.putAll(review.staged)
                            }) { Text("只选已暂存") }
                            TextButton(onClick = {
                                files.forEach { if (!it.excluded) selection.getOrPut(it.path) { it.preferred } }
                            }) { Text("全选") }
                            TextButton(enabled = selection.isNotEmpty(), onClick = { selection.clear() }) { Text("清空选择") }
                        }
                    }
                }
                itemsIndexed(files) { index, file ->
                    GitCommitFileRow(review.paths[index], file, selection[file.path]) { source ->
                        if (source == null) selection.remove(file.path) else selection[file.path] = source
                    }
                }
                if (compact) item { buttons() }
            }
            if (!compact) buttons()
        }
    }
}

@Composable
private fun GitCommitFileRow(
    path: String,
    file: GitCommitFile,
    selected: GitCommitSource?,
    choose: (GitCommitSource?) -> Unit,
) {
    val staged = file.staged
    val working = file.working
    val both = staged != null && working != null
    val detail = when {
        file.worktreeUnavailable != null -> listOfNotNull(staged?.let { "${it.label} · 已暂存" }, file.worktreeUnavailable).joinToString(" · ")
        both -> "暂存后又有改动"
        staged != null -> "${staged.label} · 已暂存" + if (file.unstaged) " · 工作区与 HEAD 一致" else ""
        else -> "${working?.label} · " + if (file.untracked) "未跟踪" else "工作区"
    }
    val colors = MaterialTheme.colorScheme
    if (file.excluded) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Text(path, style = MaterialTheme.typography.bodyMedium)
            Text("已排除 · $detail", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        return
    }
    Column {
        Row(Modifier.studioToggleRow(selected != null, enabled = true, role = Role.Checkbox) {
            choose(if (it) file.preferred else null)
        }.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = selected != null, onCheckedChange = null)
            Column(Modifier.weight(1f)) {
                Text(path, style = MaterialTheme.typography.bodyMedium)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        if (staged != null && working != null) {
            FlowRow(Modifier.fillMaxWidth().padding(start = 12.dp).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                StudioChoiceRow("暂存 · ${staged.label}", null, selected == GitCommitSource.STAGED, compact = true) {
                    choose(GitCommitSource.STAGED)
                }
                StudioChoiceRow("工作区 · ${working.label}", null, selected == GitCommitSource.WORKTREE, compact = true) {
                    choose(GitCommitSource.WORKTREE)
                }
            }
        }
    }
}
