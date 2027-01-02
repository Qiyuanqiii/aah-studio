package dev.aah.lab

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.text.DateFormat
import java.util.Date

@Composable
internal fun ProjectChangesDialog(
    tree: AndroidProjectTree, journal: ProjectChangeJournal, queue: StudioQueue,
    onChanged: () -> Unit, onClose: () -> Unit, initialId: String? = null, writable: Boolean,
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
    var busy by remember(selected, git, revision) { mutableStateOf(true) }
    var undoing by remember { mutableStateOf(false) }
    var confirming by remember(selected, writable) { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var undoError by remember(selected, revision) { mutableStateOf("") }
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
        if (selected == null || git) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    StudioChoices(listOf("任务改动", "Git 状态"), if (git) 1 else 0) { git = it == 1 }
                }
                if (error.isEmpty()) {
                    StudioIconButton(StudioSymbol.Refresh, if (git) "刷新 Git 状态" else "刷新任务改动",
                        enabled = !busy, onClick = { revision++ })
                }
            }
            HorizontalDivider(Modifier.padding(bottom = 8.dp), color = colors.outlineVariant)
        }
        if (!busy) when {
            error.isNotEmpty() -> Column(Modifier.verticalScroll(rememberScrollState())) {
                ToolNotice(error, error = true)
                StudioToolAction(StudioSymbol.Refresh, "重试") { revision++ }
            }
            git -> {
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
            opened != null -> FileChangeDiff(requireNotNull(opened))
            selected != null -> {
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    if (task != null) item {
                        Text(task.task, Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.titleMedium,
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    if (changes.isEmpty()) item {
                        Text("此任务没有文件改动记录", Modifier.padding(vertical = 12.dp),
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    }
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
                if (task != null && (task.undone || changes.isNotEmpty())) {
                    HorizontalDivider(color = colors.outlineVariant)
                    if (undoError.isNotBlank()) {
                        Box(Modifier.heightIn(max = 112.dp).verticalScroll(rememberScrollState())) {
                            ToolNotice(undoError, error = true)
                        }
                    }
                    if (task.undone) {
                        Text(
                            "这次改动已撤销", Modifier.padding(vertical = 12.dp),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        )
                    } else if (!writable) {
                        Text("任务占用工程，暂时无法撤销", Modifier.padding(vertical = 12.dp),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    } else {
                        OutlinedButton(
                            modifier = Modifier.padding(vertical = 8.dp),
                            enabled = !undoing,
                            onClick = { confirming = true },
                        ) { ToolButtonLabel(StudioSymbol.History, "撤销任务改动") }
                    }
                }
            }
            history.isEmpty() -> Text(
                "工程暂无任务改动", Modifier.padding(12.dp),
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
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(task.task, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Text("将恢复任务开始前的文件，移除本次新建的文件和目录。")
                }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } },
            confirmButton = {
                StudioButton(
                    destructive = true,
                    onClick = {
                        confirming = false
                        undoing = true
                        undoError = ""
                        scope.launch {
                            try {
                                val result = runInterruptible(Dispatchers.IO) {
                                    queue.withSelectedProjectWrite(tree.uri) { tree.undoChanges(journal, task.id) }
                                }
                                if (result.restored > 0) onChanged()
                                if (result.conflicts.isNotEmpty()) {
                                    undoError = listOfNotNull(
                                        "未撤销，请核对已变化或无法读取的路径",
                                        result.failure, result.conflicts.joinToString("\n")
                                    ).joinToString("\n")
                                } else if (result.failure != null) {
                                    undoError = if (result.restored > 0) "已恢复 ${result.restored} 项，其余未撤销\n${result.failure}"
                                        else result.failure
                                } else revision++
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                undoError = e.message ?: "撤销失败"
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
internal fun FileChangeDiff(change: ProjectChangeJournal.Change) = key(change) {
    ToolRow(change.path, StudioSymbol.File, onClick = null)
    val colors = MaterialTheme.colorScheme
    val diff by produceState<LineDiff?>(null, change) {
        value = runInterruptible(Dispatchers.Default) { LineDiff(change.before.orEmpty(), change.after.orEmpty()) }
    }
    val data = diff
    if (data == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else if (data.edits.isEmpty()) Text(
        stringResource(when {
            change.before == null -> R.string.studio_version_compare_added_empty
            change.after == null -> R.string.studio_version_compare_deleted_empty
            else -> R.string.studio_version_compare_content_equal
        }), Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium,
    )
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

@Composable
private fun DiffLine(source: ProjectDiffLines, index: Int, added: Boolean) {
    val visual = LocalStudioVisuals.current
    val marker = if (added) visual.onDiffAdded else visual.onDiffRemoved
    val line = remember(source, index) { source.displayLine(index) }
    val ending = when (line.ending) {
        "\n" -> "LF"
        "\r" -> "CR"
        "\r\n" -> "CRLF"
        else -> stringResource(R.string.studio_diff_no_newline)
    }
    val description = stringResource(
        if (added) R.string.studio_diff_added_line else R.string.studio_diff_removed_line, index + 1, ending,
    )
    Row(
        Modifier.fillMaxWidth().background(if (added) visual.diffAdded else visual.diffRemoved)
            .padding(horizontal = 12.dp, vertical = 2.dp),
    ) {
        val sign = if (added) "+" else "−"
        Text(
            sign + (index + 1).toString().padStart(3) + " $ending",
            Modifier.width(82.dp).padding(end = 6.dp).clearAndSetSemantics { contentDescription = description },
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall, color = marker,
        )
        Column(Modifier.weight(1f)) {
            if (line.content.isEmpty() || line.trailingPreview.isNotEmpty()) {
                val hint = Modifier.background(marker.copy(alpha = .08f), MaterialTheme.shapes.extraSmall)
                    .padding(horizontal = 4.dp)
                if (line.content.isEmpty()) {
                    Text(stringResource(R.string.studio_diff_empty_line), hint,
                        style = MaterialTheme.typography.labelSmall, color = marker)
                } else DiffWhitespace(line, hint, marker)
            }
            if (line.content.isNotEmpty()) SelectionContainer {
                Text(
                    line.content, Modifier.fillMaxWidth(),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (visual.mode == StudioThemeMode.NATIVE) marker else visual.colors.onSurface,
                )
            }
        }
    }
}

@Composable
private fun DiffWhitespace(line: ProjectDiffLine, modifier: Modifier, color: Color) {
    val spaces = line.trailingSpaces
    val tabs = line.trailingTabs
    val counts = listOfNotNull(
        if (spaces > 0) pluralStringResource(R.plurals.studio_diff_spaces, spaces, spaces) else null,
        if (tabs > 0) pluralStringResource(R.plurals.studio_diff_tabs, tabs, tabs) else null,
    ).joinToString(" + ")
    val summary = stringResource(R.string.studio_diff_trailing, counts)
    val spoken = if (spaces == 0 || tabs == 0) summary else {
        val space = stringResource(R.string.studio_diff_space)
        val tab = stringResource(R.string.studio_diff_tab)
        val omitted = stringResource(R.string.studio_diff_omitted)
        val order = line.trailingPreview.map {
            when (it) {
                '·' -> space
                '→' -> tab
                else -> omitted
            }
        }
        summary + ", " + order.joinToString(", ")
    }
    Text(
        "$summary  " + line.trailingPreview, modifier.clearAndSetSemantics { contentDescription = spoken },
        style = MaterialTheme.typography.labelSmall, color = color,
    )
}
