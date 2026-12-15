package dev.aah.lab

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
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
    var refresh by remember { mutableIntStateOf(0) }
    var opening by remember(taskScope) { mutableStateOf(false) }
    val list = rememberLazyListState()
    LaunchedEffect(error) { if (error.isNotBlank()) list.requestScrollToItem(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(taskScope, refresh) {
        error = ""
        try {
            sessions = withContext(Dispatchers.IO) { store.recent(taskScope) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "无法读取对话" }
    }
    val personal = taskScope.mode == TaskMode.CODE
    val colors = MaterialTheme.colorScheme
    ToolDialogFrame(if (personal) "本机对话" else "工程对话", StudioSymbol.History, onClose,
        busy = opening || (sessions == null && error.isEmpty())) {
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(vertical = 8.dp)) {
            item {
                ToolRow("新对话", StudioSymbol.Plus, onNew, enabled = !opening)
                if (error.isNotBlank()) HistoryError(error) { refresh++ }
                if (sessions?.isEmpty() == true)
                    Text("暂无对话", Modifier.padding(14.dp), color = colors.onSurfaceVariant)
            }
            items(sessions.orEmpty(), key = { it.sessionId }) { session ->
                val chosen = selected == session.sessionId
                val state = when (session.status) {
                    StudioTaskStatus.RUNNING -> "未结束"
                    StudioTaskStatus.INTERRUPTED -> "已中断"
                    StudioTaskStatus.COMPLETED -> "已完成"
                    StudioTaskStatus.FAILED -> "失败"
                    StudioTaskStatus.CANCELLED -> "已取消"
                }
                val visual = LocalStudioVisuals.current
                val shape = studioSelectionShape()
                Surface(modifier = Modifier.studioSelectionEdge(chosen, shape), shape = shape,
                    color = if (chosen) visual.selection else colors.surface,
                    contentColor = if (chosen) visual.onSelection else colors.onSurface) {
                    Row(Modifier.fillMaxWidth().selectable(selected = chosen, enabled = !opening, role = Role.Button, onClick = {
                        opening = true
                        error = ""
                        scope.launch {
                            try {
                                val record = withContext(Dispatchers.IO) { store.select(taskScope, session.sessionId) }
                                if (record == null) error = "该对话已不可用" else onSelect(record)
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { error = failure.message ?: "无法打开对话" }
                            finally { opening = false }
                        }
                    }).padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(session.task, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                            Text("$state   ${studioTime(session.updatedAtMillis)}", style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant)
                        }
                        if (chosen) StudioMark(StudioSymbol.Check, tint = colors.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryError(message: String, retry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        ToolNotice(message, error = true)
        TextButton(onClick = retry) { Text("重新加载") }
    }
}

@Composable
internal fun StudioGradleJobsDialog(refs: List<StudioGradleJobRef>, worker: GradleWorkerClient, onClose: () -> Unit) {
    var jobs by remember(refs) { mutableStateOf<Map<String, GradleJobStatus?>>(emptyMap()) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember(refs) { mutableStateOf("") }
    val list = rememberLazyListState()
    LaunchedEffect(refs, revision) {
        error = ""
        try {
            do {
                jobs = refs.associate { it.jobId to worker.jobStatus(it.jobId) }
                if (jobs.values.none { it != null && !it.terminal }) break
                delay(1500)
            } while (true)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "无法读取作业状态" }
    }
    val id = selected?.takeIf { value -> refs.any { it.jobId == value } }
    val back: () -> Unit = { selected = null }
    ToolDialogFrame(if (id == null) "Gradle 作业" else "作业日志", StudioSymbol.Build, onClose,
        busy = refs.isNotEmpty() && jobs.isEmpty() && error.isEmpty(),
        onBack = if (id == null) null else back, onRequestDismiss = if (id == null) onClose else back) {
        StudioSwitch(id, "gradle jobs", layered = true, order = { if (it == null) 0 else 1 }) { jobId ->
            if (jobId == null) {
                LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
                    state = list, contentPadding = PaddingValues(vertical = 8.dp)) {
                    item {
                        if (error.isNotBlank()) HistoryError(error) { revision++ }
                        if (refs.isEmpty()) Text("此对话暂无 Gradle 作业", Modifier.padding(14.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(refs.reversed(), key = { it.jobId }) { ref ->
                        val job = jobs[ref.jobId]
                        val state = job?.label ?: when {
                            ref.jobId in jobs -> "构建器未登记"
                            error.isNotBlank() -> "状态不可用"
                            else -> "读取中"
                        }
                        ListItem(
                            headlineContent = { Text(job?.title ?: "Gradle 作业", maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            supportingContent = {
                                Text(listOfNotNull(state, job?.counts, job?.testFilter?.takeUnless(String::isBlank)).joinToString("\n"),
                                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                            },
                            trailingContent = { if (job != null) StudioMark(StudioSymbol.Chevron, Modifier.size(16.dp)) },
                            modifier = Modifier.clickable(enabled = job != null, role = Role.Button) { selected = ref.jobId },
                        )
                    }
                    if (jobs.values.any { it == null } && error.isBlank()) item {
                        TextButton(onClick = { revision++ }) { Text("刷新作业") }
                    }
                }
            } else GradleLog(jobId, jobs[jobId], worker, error, refreshStatus = { revision++ })
        }
    }
}

@Composable
private fun GradleLog(id: String, status: GradleJobStatus?, worker: GradleWorkerClient, statusError: String,
    refreshStatus: () -> Unit) {
    // Keep actual byte boundaries returned by the worker, including short UTF-8 pages.
    var offsets by rememberSaveable(id) { mutableStateOf(longArrayOf(0L)) }
    val offset = offsets.last()
    var page by remember(id, offset) { mutableStateOf<GradleJobLog?>(null) }
    var error by remember(id, offset) { mutableStateOf("") }
    var stopping by remember(id) { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(id, offset, refresh) {
        page = null
        error = ""
        try {
            page = worker.jobLog(id, offset, 16_384)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "无法读取作业日志" }
    }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(key(id, offset) { rememberScrollState() })
            .padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            status?.let { job ->
                Text(job.title, style = MaterialTheme.typography.titleMedium)
                if (job.testFilter.isNotBlank()) Text(job.testFilter, style = MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(listOfNotNull(job.label, job.counts).joinToString(" · "), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium)
                    if (!job.terminal) TextButton(enabled = !stopping, onClick = {
                        stopping = true
                        scope.launch {
                            try {
                                checkNotNull(worker.cancelJob(id)) { "构建器未找到此作业" }
                                refreshStatus()
                                refresh++
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { error = failure.message ?: "无法停止作业" }
                            finally { stopping = false }
                        }
                    }) { Text("停止作业", color = MaterialTheme.colorScheme.error) }
                }
            }
            if (statusError.isNotBlank()) ToolNotice(statusError, error = true)
            if (error.isNotBlank()) ToolNotice(error, error = true)
            if (page == null && error.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
            page?.let { chunk ->
                if (chunk.text.isEmpty()) Text("暂无日志", color = MaterialTheme.colorScheme.onSurfaceVariant)
                else SelectionContainer {
                    Text(chunk.text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            if (offsets.size > 2) TextButton(onClick = { offsets = longArrayOf(0L) }) { Text("回到开头") }
            TextButton(onClick = { if (offsets.size > 1) offsets = offsets.copyOf(offsets.size - 1) },
                enabled = offsets.size > 1) { Text("上一页") }
            StudioIconButton(StudioSymbol.Refresh, "刷新", onClick = { refreshStatus(); refresh++ })
            val next = page?.nextOffset
            TextButton(onClick = { if (next != null && next > offsets.last()) offsets = offsets + next }, enabled = next != null &&
                next > offset && next < maxOf(page?.logSize ?: 0L, status?.logSize ?: 0L)) { Text("下一页") }
        }
    }
}
