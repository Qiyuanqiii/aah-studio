package dev.aah.lab

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.eclipse.jgit.diff.HistogramDiff
import org.eclipse.jgit.diff.RawText
import org.eclipse.jgit.diff.RawTextComparator
import java.text.DateFormat
import java.util.Date

@Composable
internal fun ProjectChangesDialog(
    tree: AndroidProjectTree, journal: ProjectChangeJournal, onChanged: () -> Unit, onClose: () -> Unit,
    initialId: String? = null, writable: Boolean = true,
) = key(tree.uri) {
    val scope = rememberCoroutineScope()
    val project = tree.journalKey
    var git by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var history by remember { mutableStateOf(emptyList<ProjectChangeJournal.Task>()) }
    var selected by remember { mutableStateOf(initialId) }
    var changes by remember { mutableStateOf(emptyList<ProjectChangeJournal.Change>()) }
    var opened by remember { mutableStateOf<ProjectChangeJournal.Change?>(null) }
    var gitOutput by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var undoing by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val task = history.firstOrNull { it.id == selected }
    fun back() {
        when {
            opened != null -> opened = null
            selected != null && !git -> selected = null
            else -> onClose()
        }
    }
    LaunchedEffect(selected, git, revision) {
        busy = true
        error = ""
        try {
            if (git) gitOutput = runInterruptible(Dispatchers.IO) { tree.gitStatus() }
            else {
                history = runInterruptible(Dispatchers.IO) { journal.history(project) }
                changes = selected?.let { id -> runInterruptible(Dispatchers.IO) { journal.review(project, id) } }.orEmpty()
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "读取变更失败" }
        finally { busy = false }
    }
    val showBack = opened != null || (selected != null && !git)
    val colors = MaterialTheme.colorScheme
    ToolDialogFrame(
        title = when {
            opened != null -> "文件差异"
            showBack -> "任务改动"
            else -> "变更审阅"
        },
        symbol = StudioSymbol.Git,
        onDismiss = { if (!undoing) onClose() },
        onRequestDismiss = { if (!undoing) back() },
        onBack = if (showBack) ::back else null,
        backEnabled = !undoing,
        dismissEnabled = !undoing,
        busy = busy || undoing,
    ) {
        Spacer(Modifier.height(12.dp))
        if (selected == null || git) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = !git, onClick = { git = false }, label = { Text("任务改动") },
                    leadingIcon = { StudioMark(StudioSymbol.History, Modifier.size(16.dp)) },
                )
                Spacer(Modifier.width(8.dp))
                FilterChip(
                    selected = git, onClick = { git = true }, label = { Text("Git 状态") },
                    leadingIcon = { StudioMark(StudioSymbol.Git, Modifier.size(16.dp)) },
                )
                Spacer(Modifier.weight(1f))
                AnimatedVisibility(git) {
                    IconButton(onClick = { revision++ }, enabled = !busy) {
                        StudioMark(StudioSymbol.Refresh, Modifier.size(20.dp), description = "刷新 Git 状态")
                    }
                }
            }
            HorizontalDivider(Modifier.padding(top = 6.dp, bottom = 10.dp), color = colors.outlineVariant)
        }
        if (error.isNotEmpty()) ToolNotice(error, error = true)
        if (!busy) when {
            git && error.isEmpty() -> {
                if (gitOutput.isBlank()) {
                    ToolRow("工作区没有变更", StudioSymbol.Check, onClick = null)
                } else {
                    Text(
                        "左列为暂存区，右列为工作区",
                        Modifier.padding(bottom = 8.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = colors.surfaceContainerLow,
                    ) {
                        val lines = remember(gitOutput) { gitOutput.lines() }
                        LazyColumn(
                            Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            items(lines) { line ->
                                SelectionContainer {
                                    Text(
                                        line, Modifier.padding(vertical = 3.dp),
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            git -> Unit
            opened != null -> FileChangeDiff(requireNotNull(opened))
            selected != null -> {
                Text(task?.task.orEmpty(), style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    items(changes, key = { it.path }) { change ->
                        val status = when {
                            change.pending -> "写入中断，待核对"
                            change.directory -> "新建目录"
                            change.before == null -> "新增"
                            change.after == null -> "删除"
                            else -> "修改"
                        }
                        ToolRow(
                            label = change.path.substringAfterLast('/'),
                            symbol = if (change.directory) StudioSymbol.Folder else StudioSymbol.File,
                            onClick = if (change.directory) null else ({ opened = change }),
                            supporting = listOf(status, change.path.substringBeforeLast('/', "")).filter(String::isNotEmpty).joinToString(" · "),
                            enabled = !undoing,
                        )
                    }
                }
                if (task?.undone == true || changes.isNotEmpty()) {
                    HorizontalDivider(color = colors.outlineVariant)
                    if (task?.undone == true) {
                        Text(
                            "这次改动已撤销", Modifier.padding(vertical = 12.dp),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        )
                    } else {
                        OutlinedButton(
                            modifier = Modifier.padding(vertical = 8.dp),
                            enabled = !undoing && writable,
                            onClick = { confirming = true },
                        ) { ToolButtonLabel(StudioSymbol.History, "撤销这次任务的改动") }
                    }
                }
            }
            history.isEmpty() && error.isEmpty() -> Text(
                "这个工程还没有助手改动记录", Modifier.padding(12.dp),
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
            )
            else -> LazyColumn {
                items(history, key = { it.id }) { item ->
                    val date = remember(item.updatedAt) {
                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(item.updatedAt))
                    }
                    ToolRow(
                        label = item.task,
                        symbol = StudioSymbol.History,
                        supporting = "$date · ${item.changeCount} 项" + if (item.undone) " · 已撤销" else "",
                        onClick = { selected = item.id },
                    )
                }
            }
        }
    }
    if (confirming && writable && task != null) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            icon = { StudioMark(StudioSymbol.Warning, tint = colors.error) },
            title = { Text("撤销这次任务的改动？") },
            text = { Text("修改过的文件将恢复到任务开始前，新建的文件将移除。") },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError),
                    onClick = {
                        confirming = false
                        undoing = true
                        error = ""
                        scope.launch {
                            try {
                                val result = runInterruptible(Dispatchers.IO) { tree.undoChanges(journal, task.id) }
                                if (result.restored > 0) onChanged()
                                if (result.conflicts.isNotEmpty()) {
                                    error = "以下路径在任务后发生了变化\n" + result.conflicts.joinToString("\n")
                                } else if (result.failure != null) error = result.failure.orEmpty()
                                else revision++
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = e.message ?: "撤销失败"
                            } finally {
                                undoing = false
                            }
                        }
                    },
                ) { ToolButtonLabel(StudioSymbol.History, "撤销改动") }
            },
        )
    }
}

@Composable
internal fun FileChangeDiff(change: ProjectChangeJournal.Change) {
    ToolRow(change.path, StudioSymbol.File, onClick = null)
    val colors = MaterialTheme.colorScheme
    val diff by produceState<LineDiff?>(null, change) {
        value = runInterruptible(Dispatchers.Default) { LineDiff(change.before.orEmpty(), change.after.orEmpty()) }
    }
    val data = diff
    if (data == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else if (data.edits.isEmpty()) Text("空文件", Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
    else LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 12.dp)) {
        for (edit in data.edits) {
            item { Text("@@ -${edit.beginA + if (edit.lengthA == 0) 0 else 1},${edit.lengthA} +${edit.beginB + if (edit.lengthB == 0) 0 else 1},${edit.lengthB} @@",
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth().background(colors.surfaceContainerHigh).padding(horizontal = 12.dp, vertical = 8.dp)) }
            items(edit.lengthA) { DiffLine(data.before, edit.beginA + it, false) }
            items(edit.lengthB) { DiffLine(data.after, edit.beginB + it, true) }
        }
    }
}

private class LineDiff(old: String, new: String) {
    val before = RawText(old.toByteArray())
    val after = RawText(new.toByteArray())
    val edits = HistogramDiff().apply { setFallbackAlgorithm(null) }.diff(RawTextComparator.DEFAULT, before, after)
}

@Composable
private fun DiffLine(source: RawText, index: Int, added: Boolean) {
    val colors = MaterialTheme.colorScheme
    val line = remember(source, index) {
        source.getString(index).replace("\r", "␍") + if (index == source.size() - 1 && source.isMissingNewlineAtEnd) " ⟨无行尾换行⟩" else ""
    }
    SelectionContainer(
        Modifier.fillMaxWidth().background(if (added) colors.primaryContainer else colors.errorContainer)
            .padding(horizontal = 12.dp, vertical = 2.dp),
    ) {
        Text(
            (index + 1).toString().padStart(4) + (if (added) "  + " else "  − ") + line,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
            color = if (added) colors.onPrimaryContainer else colors.onErrorContainer,
        )
    }
}
