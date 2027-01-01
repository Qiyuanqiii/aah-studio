package dev.aah.lab

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberConversationGroups(sessions: List<StudioTaskSummary>): Map<ConversationPeriod, List<StudioTaskSummary>> {
    val clock by produceState(java.time.ZonedDateTime.now()) {
        while (true) {
            val now = java.time.ZonedDateTime.now()
            value = now
            val midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
            delay(java.time.Duration.between(now, midnight).toMillis().coerceIn(1000L, 60_000L))
        }
    }
    return remember(sessions, clock.toLocalDate(), clock.zone) {
        conversationGroups(sessions, clock.toLocalDate(), clock.zone)
    }
}

// Use stable scope values for saveable state. TaskMode's identity hash can change after process death.
@Composable
internal fun StudioProjectHistoryDialog(
    taskScope: StudioTaskScope,
    store: StudioTaskStore,
    selected: String?,
    drafts: StudioDrafts,
    records: List<StudioTaskRecord>,
    onResumeCurrent: () -> Unit,
    onSelect: (StudioTaskRecord, String) -> Unit,
    onNew: () -> Unit,
    onClose: () -> Unit,
    onChanged: () -> Unit,
) = key(taskScope.mode.name, taskScope.target, taskScope.endpoint, taskScope.model, taskScope.planProfile) {
    var sessions by remember { mutableStateOf<List<StudioTaskSummary>?>(null) }
    var showDrafts by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(refresh) {
        error = ""
        try {
            sessions = withContext(Dispatchers.IO) { store.recent(taskScope) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "无法读取对话" }
    }

    fun update(id: String, pin: Boolean? = null, title: String? = null) {
        if (busy) return
        busy = true
        editing = null
        error = ""
        scope.launch {
            try {
                sessions = withContext(Dispatchers.IO) { store.updateConversation(taskScope, id, pin, title) }
                if (title != null) query = ""
                list.requestScrollToItem(0)
                onChanged()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "无法保存对话设置" }
            finally { busy = false }
        }
    }

    fun open(id: String, search: String, fromDraft: Boolean = false) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try {
                val record = withContext(Dispatchers.IO) {
                    store.select(taskScope, id) ?: if (fromDraft) store.conversationFromTask(taskScope, id) else null
                }
                if (record == null) error = "该对话已不可用" else onSelect(record, search)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "无法打开对话" }
            finally { busy = false }
        }
    }

    // Task progress changes frequently. Only a different set of sessions needs another draft lookup.
    val taskIds = remember(records) {
        records.asSequence().filter { it.scope == taskScope }.map { it.sessionId }.toSet()
    }
    val recent = sessions
    // Keep the open inbox and its undo action alive while another lookup runs in this scope.
    var available by remember(drafts) { mutableStateOf<DraftBoxSnapshot?>(null) }
    val revision = drafts.revision
    LaunchedEffect(drafts, recent, taskIds, refresh, revision) {
        if (recent == null) return@LaunchedEffect
        val next = withContext(Dispatchers.IO) {
            drafts.loadDraftBox(taskScope, recent, records) { store.draftSummary(taskScope, it) }
        }
        // A clear or undo can happen before Compose cancels this old effect.
        if (revision == drafts.revision) available = next
    }
    val box = available
    val draftError = box?.readFailure?.let {
        it.message?.takeIf(String::isNotBlank) ?: stringResource(R.string.studio_draft_box_read_failure)
    }.orEmpty()
    val visibleError = error.ifBlank { draftError }
    val term = query.trim()
    val results by key(sessions, term, refresh) {
        produceState<List<StudioTaskSummary>?>(if (term.isEmpty()) sessions else null) {
            val source = sessions ?: return@produceState
            if (term.isEmpty()) return@produceState
            delay(200)
            try {
                value = withContext(Dispatchers.IO) { store.searchConversations(taskScope, source, term) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "无法搜索对话，请重试" }
        }
    }
    val groups = rememberConversationGroups(results.orEmpty())
    LaunchedEffect(visibleError, term) { list.requestScrollToItem(0) }
    if (showDrafts && box != null) {
        StudioDraftBoxDialog(drafts, box, selected, busy, visibleError,
            onBack = { showDrafts = false; error = "" }, onClose = onClose,
            onRemoved = { key -> available = available?.without(key) }, onRetry = { refresh++ },
            onContinue = { id ->
                when {
                    id == selected -> onResumeCurrent()
                    id == null -> onNew()
                    else -> open(id, "", fromDraft = true)
                }
            })
    } else ToolDialogFrame(if (taskScope.mode == TaskMode.CODE) "本机对话" else "工程对话", StudioSymbol.History, onClose,
        busy = busy || (results == null && error.isEmpty()), dismissEnabled = !busy,
        onRequestDismiss = { if (!busy) onClose() }) {
        val focus = LocalFocusManager.current
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(query, { query = it }, Modifier.weight(1f), singleLine = true,
                label = { Text("搜索标题或对话内容", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                trailingIcon = if (query.isEmpty()) null else ({
                    StudioIconButton(StudioSymbol.Close, "清空搜索", onClick = { query = "" })
                }))
            DraftBoxAction(box?.count ?: 0, enabled = !busy && box != null) {
                focus.clearFocus()
                error = ""
                showDrafts = true
            }
            StudioToolAction(StudioSymbol.Plus, if (box?.hasDraft(null) == true) "继续草稿" else "新对话", enabled = !busy, action = onNew)
        }
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 10.dp)) {
            if (visibleError.isNotBlank()) item { HistoryError(visibleError) { refresh++ } }
            else if (results?.isEmpty() == true) item {
                Text(if (term.isEmpty()) "暂无对话" else "没有找到匹配的对话",
                    Modifier.padding(14.dp), color = colors.onSurfaceVariant)
            }
            groups.forEach { (group, rows) ->
                item {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(group.label), style = MaterialTheme.typography.labelLarge, color = colors.primary)
                        Text(rows.size.toString(), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        HorizontalDivider(Modifier.weight(1f), color = colors.outlineVariant)
                    }
                }
                items(rows, key = { it.sessionId }) { session ->
                    HistoryRow(session, term, selected == session.sessionId, box?.hasDraft(session.sessionId) == true, enabled = !busy, onOpen = {
                        // A nickname is not necessarily part of the conversation.
                        open(session.sessionId, if (session.match != null) term else "")
                    },
                        onPin = { update(session.sessionId, pin = !session.pinned) },
                        onRename = { editing = session.sessionId },
                        onExport = {
                            focus.clearFocus()
                            exporting = session.sessionId
                        })
                }
            }
        }
        sessions?.find { it.sessionId == editing }?.let { session ->
            RenameConversation(session, onDismiss = { editing = null }) { update(session.sessionId, title = it) }
        }
        sessions?.find { it.sessionId == exporting }?.let { session ->
            StudioConversationExportDialog(taskScope, store, session) { exporting = null }
        }
    }
}

@Composable
internal fun StudioDraftBadge(selected: Boolean) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.small,
        color = if (selected) LocalStudioVisuals.current.onSelection.copy(alpha = .13f) else colors.secondaryContainer,
        contentColor = if (selected) LocalStudioVisuals.current.onSelection else colors.onSecondaryContainer) {
        Text(stringResource(R.string.studio_home_draft_badge), Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun HistoryRow(
    session: StudioTaskSummary, term: String, chosen: Boolean, draft: Boolean, enabled: Boolean,
    onOpen: () -> Unit, onPin: () -> Unit, onRename: () -> Unit, onExport: () -> Unit,
) {
    val state = when (session.status) {
        StudioTaskStatus.RUNNING -> "未结束"
        StudioTaskStatus.INTERRUPTED -> "已中断"
        StudioTaskStatus.COMPLETED -> "已完成"
        StudioTaskStatus.FAILED -> "失败"
        StudioTaskStatus.CANCELLED -> "已取消"
    }
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val shape = studioSelectionShape()
    val muted = if (chosen) visual.onSelection else colors.onSurfaceVariant
    fun highlight(text: String) = buildAnnotatedString {
        append(text)
        if (term.isEmpty()) return@buildAnnotatedString
        val style = SpanStyle(background = muted.copy(alpha = .18f), fontWeight = FontWeight.Bold)
        var start = text.indexOf(term, ignoreCase = true)
        while (start >= 0) {
            addStyle(style, start, start + term.length)
            start = text.indexOf(term, start + term.length, ignoreCase = true)
        }
    }
    Surface(Modifier.studioSelectionEdge(chosen, shape), shape = shape,
        color = if (chosen) visual.selection else colors.surface,
        contentColor = if (chosen) visual.onSelection else colors.onSurface) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).selectable(selected = chosen, enabled = enabled,
                role = Role.Button, onClick = onOpen).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(highlight(session.task), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    session.match?.let { Text(highlight(it), maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium, color = muted) }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (draft) StudioDraftBadge(chosen)
                        Text("$state  ·  ${studioTime(session.updatedAtMillis)}", style = MaterialTheme.typography.bodySmall,
                            color = muted)
                    }
                }
                if (chosen) StudioMark(StudioSymbol.Check, Modifier.size(18.dp))
            }
            StudioIconButton(if (session.pinned) StudioSymbol.Pinned else StudioSymbol.Pin,
                (if (session.pinned) "取消置顶" else "置顶") + " · " + session.task,
                tint = if (session.pinned && !chosen) colors.primary else muted, enabled = enabled, onClick = onPin)
            if (LocalConfiguration.current.screenWidthDp / LocalDensity.current.fontScale >= 440) {
                StudioIconButton(StudioSymbol.Edit, "重命名 · " + session.task, tint = muted, enabled = enabled, onClick = onRename)
                StudioIconButton(StudioSymbol.Download, "导出对话 · " + session.task, tint = muted,
                    enabled = enabled, onClick = onExport)
            } else {
                StudioActionMenu(listOf(
                    StudioProjectAction(StudioSymbol.Edit, "重命名", run = onRename),
                    StudioProjectAction(StudioSymbol.Download, "导出对话", run = onExport),
                ), enabled) { state, open ->
                    StudioIconButton(StudioSymbol.Menu, "更多操作 · " + session.task, tint = muted,
                        modifier = state, enabled = enabled, onClick = open)
                }
            }
        }
    }
}

@Composable
private fun RenameConversation(session: StudioTaskSummary, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var title by rememberSaveable(session.sessionId) { mutableStateOf(session.task) }
    val name = title.trim()
    val count = name.codePointCount(0, name.length)
    val valid = count in 1..120 && name.none { it.isISOControl() }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("重命名对话") },
        text = {
            Column {
                OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("对话标题") }, isError = !valid,
                    supportingText = { Text("只修改显示名称  ·  $count / 120") },
                    trailingIcon = { StudioIconButton(StudioSymbol.Close, "清空标题", onClick = { title = "" }) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (valid) onSave(name) }))
                if (session.originalTitle != title) TextButton(onClick = { title = session.originalTitle }) {
                    Text("恢复原标题")
                }
            }
        },
        confirmButton = { TextButton(enabled = valid && name != session.task, onClick = { onSave(name) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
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
