package dev.aah.lab

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun StudioProjectHistoryDialog(
    taskScope: StudioTaskScope,
    store: StudioTaskStore,
    selected: String?,
    onSelect: (StudioTaskRecord) -> Unit,
    onNew: () -> Unit,
    onClose: () -> Unit,
) {
    var sessions by remember(taskScope) { mutableStateOf<List<StudioTaskSummary>?>(null) }
    var error by remember(taskScope) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    LaunchedEffect(taskScope) {
        try {
            sessions = withContext(Dispatchers.IO) { store.recent(taskScope) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取会话"
        }
    }
    val personal = taskScope.mode == TaskMode.CODE
    ToolDialogFrame(if (personal) "本机会话" else "工程会话", StudioSymbol.History, onClose, busy = sessions == null && error.isEmpty()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onNew) { Text("新会话") }
        }
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        if (sessions?.isEmpty() == true) Text("暂无会话", color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.weight(1f)) {
            items(sessions.orEmpty(), key = { it.sessionId }) { session ->
                ListItem(
                    headlineContent = { Text(session.task, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        Text(when (session.status) {
                            StudioTaskStatus.RUNNING, StudioTaskStatus.INTERRUPTED -> "已中断"
                            StudioTaskStatus.COMPLETED -> "已结束"
                            StudioTaskStatus.FAILED -> "失败"
                            StudioTaskStatus.CANCELLED -> "已取消"
                        })
                    },
                    colors = ListItemDefaults.colors(containerColor = if (selected == session.sessionId)
                        MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface),
                    modifier = Modifier.clickable {
                        scope.launch {
                            try {
                                val record = withContext(Dispatchers.IO) { store.select(taskScope, session.sessionId) }
                                if (record == null) error = "该会话已不可用" else onSelect(record)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                error = failure.message ?: "无法打开会话"
                            }
                        }
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

@Composable
internal fun StudioGradleJobsDialog(refs: List<StudioGradleJobRef>, worker: GradleWorkerClient, onClose: () -> Unit) {
    var jobs by remember { mutableStateOf<Map<String, GradleJobStatus?>>(emptyMap()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var offset by remember { mutableStateOf(0L) }
    var page by remember { mutableStateOf<GradleJobLog?>(null) }
    var refresh by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    LaunchedEffect(refs) {
        try {
            do {
                jobs = refs.associate { it.jobId to worker.jobStatus(it.jobId) }
                if (jobs.values.none { it != null && !it.terminal }) break
                delay(1500)
            } while (true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取作业状态"
        }
    }
    LaunchedEffect(selected, offset, refresh) {
        val id = selected ?: return@LaunchedEffect
        page = null
        error = ""
        try {
            page = worker.jobLog(id, offset, 16_384)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取作业日志"
        }
    }
    val id = selected
    val status = id?.let(jobs::get)
    ToolDialogFrame(if (id == null) "Gradle 作业" else status?.title ?: "作业日志", StudioSymbol.Build, onClose,
        busy = id != null && page == null && error.isEmpty(),
        onBack = if (id != null) ({ selected = null; error = "" }) else null,
    ) {
        if (error.isNotEmpty()) Text(error, Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.error)
        if (id == null) {
            if (refs.isEmpty()) Text("此会话暂无 Gradle 作业", Modifier.padding(vertical = 14.dp))
            LazyColumn(Modifier.weight(1f)) {
                items(refs.reversed(), key = { it.jobId }) { ref ->
                    val job = jobs[ref.jobId]
                    ListItem(
                        headlineContent = { Text(job?.title ?: "Gradle 作业", maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            val state = job?.label ?: if (ref.jobId in jobs) "构建器未登记" else "读取中"
                            Text(listOfNotNull(job?.testFilter?.takeUnless(String::isBlank), state, job?.counts).joinToString("\n"),
                                maxLines = 3, overflow = TextOverflow.Ellipsis)
                        },
                        modifier = Modifier.clickable(enabled = job != null) { offset = 0; selected = ref.jobId },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(listOfNotNull(status?.label, status?.counts).joinToString(" · "), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall)
                if (status != null && !status.terminal) TextButton(onClick = {
                    scope.launch {
                        try {
                            val stopped = worker.cancelJob(id)
                            jobs = jobs + (id to stopped)
                            refresh++
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = failure.message ?: "无法停止作业"
                        }
                    }
                }) { Text("停止作业") }
            }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                SelectionContainer {
                    Text(page?.let { it.text.ifEmpty { "暂无日志" } }.orEmpty(),
                        modifier = Modifier.padding(vertical = 8.dp), fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { offset = 0 }, enabled = offset > 0L) { Text("回到开头") }
                TextButton(onClick = { refresh++ }) { Text("刷新") }
                val next = page?.nextOffset
                TextButton(onClick = { if (next != null) offset = next }, enabled = next != null &&
                    next > offset && next < maxOf(page?.logSize ?: 0L, status?.logSize ?: 0L)) { Text("下一页") }
            }
        }
    }
}
