package dev.aah.lab

import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal fun studioTime(time: Long) = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(time))

private val StudioTaskRecord.projectLabel: String?
    get() = run?.project?.takeUnless { it.isBlank() || task == "本机构建 APK · $it" }

@Composable
internal fun StudioPageFrame(title: String, back: () -> Unit, actions: @Composable RowScope.() -> Unit = {},
    detail: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(enabled = LocalStudioActive.current, onBack = back)
    // Match the phone destination header. A tablet drawer has no persistent bottom navigation.
    val root = !detail && LocalConfiguration.current.screenWidthDp < 600
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    // Both task and library destinations live under StudioDestinations. Use its
    // window-sized glass backdrop rather than reprojecting it into this pane.
    val glass = visual.mode == StudioThemeMode.MIST && !visual.highContrast
    Surface(Modifier.fillMaxSize(),
        color = if (glass) Color.Transparent else if (root) colors.background else colors.surface,
        contentColor = if (root) colors.onBackground else colors.onSurface) {
        Box(Modifier.safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 1100.dp).fillMaxSize()) {
                // Keep Back and its title together; move the actions to the next line before hiding the title.
                FlowRow(Modifier.fillMaxWidth().heightIn(min = if (root) 54.dp else 64.dp)
                    .padding(start = if (root) 20.dp else 16.dp, end = if (root) 8.dp else 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.Center) {
                    Row(Modifier.align(Alignment.CenterVertically).heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (!root) StudioIconButton(StudioSymbol.Back, "返回", onClick = back)
                        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row(Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically,
                        content = actions)
                }
                Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (root) 20.dp else 16.dp),
                    content = content)
            }
        }
    }
}

/** Reserve a stable slot so selecting a long task or project title never changes the row height. */
@Composable
internal fun StudioListSelectionMark(selected: Boolean, modifier: Modifier = Modifier) {
    val visibility by animateFloatAsState(if (selected) 1f else 0f, tween(155), label = "list selection")
    StudioMark(StudioSymbol.Check, modifier.size(18.dp).graphicsLayer { alpha = visibility },
        LocalStudioVisuals.current.onSelection)
}

@Composable
internal fun TaskCenter(queue: StudioQueue, records: List<StudioTaskRecord>, id: String,
    select: (String) -> Unit, close: () -> Unit, notifications: () -> Unit, version: (String) -> Unit,
    open: (StudioTaskRecord) -> Unit, composeTask: () -> Unit) {
    val selected = records.find { it.changeId == id }
    var tab by rememberSaveable { mutableStateOf<Int?>(null) }
    val group = selected?.phase?.group ?: tab ?: records.minOfOrNull { it.phase.group } ?: 0
    LaunchedEffect(selected?.phase?.group) { selected?.let { tab = it.phase.group } }
    var budget by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val lists = List(3) { key(it) { rememberLazyListState() } }
    val groups = remember(records) { records.sortedByDescending { it.updatedAtMillis }.groupBy { it.phase.group } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 744.dp && records.isNotEmpty()
        val detail = !wide && selected != null
        val current = selected ?: groups[group]?.firstOrNull()?.takeIf { wide && id.isEmpty() }
        StudioPageFrame(if (detail) stringResource(R.string.studio_home_task_detail) else stringResource(StudioPage.TASKS.label), { if (detail) select("") else close() }, detail = detail, actions = {
            if (!detail && Build.VERSION.SDK_INT >= 33 && !context.getSystemService(NotificationManager::class.java).areNotificationsEnabled())
                TextButton(onClick = notifications) { Text("开启通知") }
            TextButton(onClick = { budget = true }) { Text("预算") }
        }) {
            StudioListDetail(wide, 304.dp, current?.changeId, "task detail", list = {
                Column(Modifier.fillMaxSize()) {
                    StudioChoices(listOf("执行中", "等我处理", "已结束"), group) {
                        // Re-selecting the visible group must not replace a chosen detail with its first row.
                        // A missing deep link can still be cleared by tapping the current group.
                        if (it != group || selected == null) {
                            tab = it
                            select("")
                        }
                    }
                    if (id.isNotEmpty() && selected == null && records.isNotEmpty()) {
                        Text("未找到原任务", Modifier.padding(12.dp), color = colors.error)
                    }
                    StudioSwitch(group, "task groups", order = { it }) { index ->
                        val rows = groups[index].orEmpty()
                        if (rows.isEmpty()) {
                            val title = listOf("暂无执行中的任务", "暂无待处理任务", "暂无已结束任务")[index]
                            if (records.isEmpty() && id.isEmpty() && index == 0) {
                                StudioEmptyState(StudioSymbol.History, title, "输入任务", composeTask)
                            } else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(title, Modifier.padding(16.dp), color = colors.onSurfaceVariant)
                            }
                        } else LazyColumn(state = lists[index], contentPadding = PaddingValues(vertical = 8.dp)) {
                            items(rows, key = { it.changeId }) { item ->
                                TaskListRow(item, current?.changeId == item.changeId, wide) { select(item.changeId) }
                            }
                        }
                    }
                }
            }) { changeId ->
                records.find { it.changeId == changeId }?.let { item ->
                    // Retrying a superseded turn creates a new session in the same scope.
                    val retry = if (item.status == StudioTaskStatus.FAILED) records.firstOrNull {
                        !it.phase.ended && it.scope == item.scope && it.run?.fact("retryOf") == changeId
                    } else null
                    TaskDetail(item, queue, version, open, select, retry)
                }
            }
        }
    }
    if (budget && LocalStudioActive.current) BudgetDialog { budget = false }
}

@Composable
private fun RunPhase.studioColor(selected: Boolean = false): Color {
    val visual = LocalStudioVisuals.current
    return when {
        this == RunPhase.FAILED -> visual.colors.error
        selected && visual.mode == StudioThemeMode.NATIVE -> visual.onSelection
        this == RunPhase.DONE -> visual.success
        group == 1 -> visual.warning
        selected -> visual.onSelection
        else -> visual.colors.primary
    }
}

@Composable
private fun TaskListRow(item: StudioTaskRecord, selected: Boolean, wide: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val shape = studioSelectionShape()
    val interactions = remember { MutableInteractionSource() }
    val highlight by animateColorAsState(if (selected) visual.selection else visual.readingPanel,
        tween(155), label = "selected task")
    val muted = if (selected) visual.onSelection.copy(alpha = .86f) else colors.onSurfaceVariant
    Surface(selected = selected, onClick = onClick, interactionSource = interactions,
        modifier = Modifier.studioFocusRing(interactions, shape).studioSelectionEdge(selected, shape),
        shape = shape, color = highlight, contentColor = if (selected) visual.onSelection else colors.onSurface) {
        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(item.task, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium)
                if (wide) StudioListSelectionMark(selected)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(item.phase.title, color = item.phase.studioColor(selected), style = MaterialTheme.typography.labelMedium)
                Text(remember(item.updatedAtMillis) { studioTime(item.updatedAtMillis) },
                    style = MaterialTheme.typography.bodySmall, color = muted)
                item.projectLabel?.let { project ->
                    Text(project, maxLines = 1, color = muted, overflow = TextOverflow.MiddleEllipsis,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun TaskDetail(item: StudioTaskRecord, queue: StudioQueue, version: (String) -> Unit,
    open: (StudioTaskRecord) -> Unit, select: (String) -> Unit, retry: StudioTaskRecord?) {
    val colors = MaterialTheme.colorScheme
    val run = item.run
    val id = item.changeId
    val active by queue.active.collectAsState()
    val attempt = run?.attempt
    // Collect only work-row changes; still check tags in this frame before rendering.
    val workProgress = remember(queue) { queue.liveProgress.distinctWorkRows() }
    val progress by workProgress.collectAsState(initial = null)
    val live = progress?.snapshotFor(id, attempt)?.takeIf { LocalStudioActive.current }
    val publicWork = item.publicWorkForConversation(live)
    var workExpanded by remember(id) { mutableStateOf(false) }
    var strict by rememberSaveable(id) { mutableStateOf(false) }
    var viewer by rememberSaveable(id) { mutableStateOf("") }
    var clipped by remember(item.task) { mutableStateOf(false) }
    val app = LocalContext.current
    val missingAttachments = item.status == StudioTaskStatus.RUNNING && item.phase.group == 1 && queue.needsAttachments(item)
    val needsReview = item.requiresManualReview && active?.record?.changeId != id && item.phase.group != 0
    val note = item.displayTaskNote(run?.reason.orEmpty())
    val reason = when {
        needsReview && !item.phase.ended -> "操作缺少完成回执。请先核对结果，再取消原任务并提交剩余工作。"
        missingAttachments -> "此任务未保留附件。请回到对话，重新选择附件并提交新任务。"
        item.phase == RunPhase.DONE && note in listOf("已构建 APK", "编译测试已结束", "任务完成") -> ""
        else -> note
    }
    val step = run?.step?.takeUnless { it.isBlank() || it == note || it.startsWith("Codex 进程已退出") }
    val plan = run?.fact("plan")
    val criteria = run?.fact("criteria")
    val library = queue.library
    val revision = library.revision.collectAsState().value
    // Reset the displayed result as well as the loading coroutine when the task or library changes.
    val archives by key(library, id, item.phase, revision) {
        produceState<Result<List<StudioVersion>>?>(null) {
            value = try {
                Result.success(withContext(Dispatchers.IO) { library.list().filter { it.change == id } })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
        }
    }
    // Re-presenting an existing file archive changes the task pointer without changing the library.
    val links = archives?.getOrNull()?.let { taskVersions(item, it) }.orEmpty()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp, horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(item.phase.title, color = item.phase.studioColor(),
                style = MaterialTheme.typography.labelLarge)
            Text(studioTime(item.updatedAtMillis), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        Text(item.task, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis,
            onTextLayout = { clipped = it.hasVisualOverflow })
        val engine = run?.takeIf { it.kind == RunKind.MODEL }?.let { "${it.engine.title} 引擎" }
        val details = listOfNotNull(item.projectLabel, engine, item.scope.model.ifBlank { null },
            run?.approval?.studioTitle?.takeIf { engine != null })
        if (details.isNotEmpty())
            Text(details.joinToString(" · "), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        StudioTaskProjectSummary(item)
        StudioTestsOnlyStatus(run)
        if (run == null || run.kind == RunKind.MODEL) {
            val reader = remember(queue, item.scope, item.sessionId, id) {
                StudioConversationSource(queue.store, item.scope, item.sessionId, id).workReader(id)
            }
            val saved = StudioSavedWorkExists(id, reader, publicWork.isNotEmpty())
            if (publicWork.isNotEmpty() || saved)
                StudioPublicWorkRecordCard(id, publicWork, workExpanded, { workExpanded = it },
                    readPage = reader, knownSavedWork = saved, actualAttempt = run?.attempt)
        }
        if (reason.isNotBlank() && !item.phase.ended) Text(calendarStatusText(LocalResources.current, reason))
        val resume = !missingAttachments && !needsReview && item.phase.group == 1 &&
            item.status == StudioTaskStatus.RUNNING && active?.record?.changeId != id
        if (resume && run?.kind == RunKind.MODEL && run.approval != ApprovalMode.REQUEST) {
            Row(Modifier.studioToggleRow(strict, enabled = true, role = Role.Checkbox) { strict = it }
                .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Checkbox(checked = strict, onCheckedChange = null)
                Text("后续操作改为请求审批", style = MaterialTheme.typography.bodyMedium,
                    color = if (strict) colors.onPrimaryContainer else colors.onSurface)
            }
        }
        val extra = item.phase == RunPhase.BUDGET
        if (resume && extra) Text("继续将增加 24 次请求、12 分钟和 1 次修复。", style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (run != null) {
                if (needsReview) StudioButton(onClick = { viewer = "核对更改" }) { Text("核对更改") }
                if (item.phase == RunPhase.ACTIVE || item.phase == RunPhase.QUEUED)
                    StudioButton(onClick = { queue.pause(id) }) { Text("暂停") }
                if (resume) StudioButton(onClick = { queue.resume(id, strict, extra) }) {
                    Text(if (extra) "追加预算并继续" else "核对并继续")
                }
                if (retry != null) StudioButton(onClick = { select(retry.changeId) }) {
                    Text(if (retry.sessionId == item.sessionId) "查看重试任务" else "查看新对话中的重试")
                } else if (item.status == StudioTaskStatus.FAILED && !item.hasTurnAttachments && run.pending.isEmpty())
                    StudioButton(onClick = { queue.retry(item)?.let(select) }) { Text("重试") }
            }
            for (link in links) {
                val target = link.versionId ?: continue
                StudioButton(onClick = { if (library.revision.value == revision) version(target) }) {
                    Text(when {
                        link.kind == StudioTaskVersionKind.HISTORY && link.root != null ->
                            stringResource(R.string.studio_task_version_history_project, link.root.studioTaskLabel())
                        link.kind == StudioTaskVersionKind.HISTORY -> stringResource(R.string.studio_task_version_history)
                        link.root != null -> stringResource(R.string.studio_task_version_open_project, link.root.studioTaskLabel())
                        links.size == 1 -> stringResource(R.string.studio_task_version_open)
                        link.kind == StudioTaskVersionKind.FILES -> stringResource(R.string.studio_task_version_open_files)
                        else -> stringResource(R.string.studio_task_version_open_apk)
                    })
                }
            }
            if (missingAttachments) StudioButton(onClick = { open(item) }) { Text("回到对话") }
            else OutlinedButton(onClick = { open(item) }) { Text("回到对话") }
            if (item.status == StudioTaskStatus.RUNNING && run != null)
                TextButton(onClick = { viewer = "取消任务" }) { Text("取消任务", color = colors.error) }
        }
        if (run != null) key(id) { StudioCalendarResults(run) }
        if (archives?.isFailure == true) Text(stringResource(R.string.studio_task_version_read_error), color = colors.error)
        for (link in links) if (link.versionId == null) {
            Text(when {
                link.root != null -> stringResource(R.string.studio_task_version_missing_project, link.root.studioTaskLabel())
                link.kind == StudioTaskVersionKind.FILES -> stringResource(R.string.studio_task_version_missing_files)
                else -> stringResource(R.string.studio_task_version_missing_apk)
            }, color = colors.error)
        }
        if (reason.isNotBlank() && item.phase.ended) SelectionContainer { Text(calendarStatusText(LocalResources.current, reason)) }
        if (!item.phase.ended) step?.let { Text(calendarStatusText(LocalResources.current, it), style = MaterialTheme.typography.bodyMedium) }
        if (clipped || plan != null || criteria != null) {
            val title = if (plan != null) "开发计划" else "任务要求"
            ToolRow(title, StudioSymbol.Files, { viewer = title })
        }
        if (run != null && (run.log.isNotBlank() || run.executed.isNotEmpty() || run.fact("preflight") != null))
            ToolRow("执行日志", StudioSymbol.Terminal, { viewer = "执行日志" })
        run?.fact("retryOf")?.let { prior -> ToolRow("上次执行", StudioSymbol.History, { select(prior) }) }
        if (!item.agentProgress.isEmpty && (plan == null || item.agentProgress.todos.isNotEmpty() || item.hasAgentInteraction))
            StudioAgentProgress(null, item)
        if (run != null) {
            HorizontalDivider(color = colors.outlineVariant)
            val seconds = run.elapsed / 1000
            if (run.attempt > 0) {
                val duration = if (seconds < 60) "$seconds 秒" else "${seconds / 60} 分 ${seconds % 60} 秒"
                val attempt = if (run.attempt > 1) "第 ${run.attempt} 次执行   " else ""
                val limit = if (item.phase.ended) "" else " / ${run.minutes} 分钟"
                Text("${attempt}用时 $duration$limit", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            if (run.kind == RunKind.MODEL) {
                Text("模型请求 ${run.requests} / ${run.limit}   修复 ${run.repairs} / ${run.rounds}   累计 ${run.tokens.takeIf { it > 0 } ?: "—"} tokens",
                    style = MaterialTheme.typography.bodyMedium)
                if (run.requests > 0) {
                    Text(run.inputCacheSummary(), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    run.requestMetricLines().forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    }
                    Text(item.scope.contextWindowSummary(run.latestMainInputTokens, LocalResources.current.usageText()),
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
            if (!item.phase.ended) {
                val battery = app.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val thermal = app.getSystemService(PowerManager::class.java).currentThermalStatus
                Text(listOfNotNull(if (battery in 0..100) "电量 $battery%" else null,
                    listOf("温度正常", "轻微发热", "中度发热", "严重发热", "温度过高", "紧急降温", "即将关机").getOrNull(thermal))
                    .joinToString(" · "), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
        }
    }
    if (!LocalStudioActive.current) return
    if (viewer == "取消任务" && item.status == StudioTaskStatus.RUNNING) {
        AlertDialog(onDismissRequest = { viewer = "" }, containerColor = colors.surface, title = { Text("取消任务？") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(item.task, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text("将停止任务及关联的构建作业。已写入的更改会保留。")
            } },
            confirmButton = { TextButton(onClick = { viewer = ""; queue.cancel(id) }) { Text("取消任务", color = colors.error) } },
            dismissButton = { TextButton(onClick = { viewer = "" }) { Text("返回") } })
    } else if (viewer.isNotEmpty() && viewer != "取消任务") {
        val log = viewer == "执行日志"
        ToolDialogFrame(viewer, if (log) StudioSymbol.Terminal else StudioSymbol.Files, { viewer = "" }) {
            SelectionContainer(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 14.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (viewer == "核对更改") {
                        PendingChangeReview(queue, item)
                    } else if (log && run != null) {
                        run.fact("preflight")?.let { Text(it, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium) }
                        run.executed.values.distinct().forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        if (run.log.isNotBlank()) Text(calendarStatusText(LocalResources.current, item.displayTaskLog()), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    } else {
                        Text(item.task)
                        if (criteria != null) {
                            Text("验收条件", style = MaterialTheme.typography.titleMedium)
                            Text(criteria)
                        }
                        if (plan != null) {
                            Text("步骤", style = MaterialTheme.typography.titleMedium)
                            Text(plan)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PendingChangeReview(queue: StudioQueue, item: StudioTaskRecord) {
    val pending = item.run?.pending?.values.orEmpty()
    val projects = item.projects
    if (projects == null) {
        if ("git_commit" in pending) Text("请在原工程核对最近一次 Git 提交和暂存区，确认哪些改动已提交。")
        if ("git_push" in pending) Text("请在远端核对当前分支的最新提交，确认推送是否生效。")
        return
    }
    val journal = remember(queue) { ProjectChangeJournal(queue.app.filesDir.resolve("project-changes")) }
    val roots = listOf(projects.primary) + projects.secondary
    val affected = roots.filter { root -> pending.any { it.startsWith(root.id) } }
    for (root in affected.ifEmpty { roots }) key(root.id) {
        val role = if (root.id == projects.primary.id) "主工程" else "次工程"
        Text("$role · ${root.studioTaskLabel()}", style = MaterialTheme.typography.titleMedium)
        pending.filter { it.startsWith(root.id) }.forEach {
            val name = it.substringAfter(" · ")
            Text("待核对 · " + if (name in crossProjectMutations) studioToolTimelineLabel(name) else name)
        }
        val report by produceState<String?>(null, item.changeId, root) {
            value = try {
                withContext(Dispatchers.IO) {
                    queue.project.validateTaskProject(projects, root.id)
                    val tree = AndroidProjectTree(queue.app, Uri.parse(root.uri))
                    journal.review(tree.journalKey, item.changeId).joinToString("\n") { change ->
                        val status = when {
                            change.directory -> "目录，请手动核对"
                            else -> try {
                                when (tree.readFile(change.path)) {
                                    change.after -> "与预期内容一致"
                                    change.before -> "与原内容一致"
                                    else -> "内容已变化"
                                }
                            } catch (e: ProjectAccessException) { "文件不可读，请手动核对" }
                        }
                        "${change.path} · $status"
                    }.ifEmpty { "没有文件记录，请核对工程或构建作业的实际结果。" }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { "无法读取原工程，请检查目录授权并手动核对。" }
        }
        Text(report ?: "正在核对…", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun BudgetDialog(close: () -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("studio-budget", Context.MODE_PRIVATE)
    val options = listOf(Triple("requests", 48, 1..240), Triple("minutes", 30, 1..180), Triple("repairs", 3, 0..12))
    var values by rememberSaveable { mutableStateOf(options.map { prefs.getInt(it.first, it.second).toString() }) }
    AlertDialog(onDismissRequest = close, containerColor = MaterialTheme.colorScheme.surface, title = { Text("新任务预算") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            options.forEachIndexed { i, (_, _, range) ->
                val invalid = values[i].toIntOrNull() !in range
                OutlinedTextField(values[i], { value -> values = values.toMutableList().also { it[i] = value } },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, isError = invalid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number,
                        imeAction = if (i == options.lastIndex) ImeAction.Done else ImeAction.Next),
                    label = { Text(listOf("模型请求次数", "有效运行分钟", "修复次数")[i] + "（${range.first}–${range.last}）") })
            }
            Text("单回合最多 24 次请求、48 次工具调用和 12 分钟，部分任务上限更低。单次输出按模型设置。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, confirmButton = {
        StudioButton(enabled = options.indices.all { values[it].toIntOrNull() in options[it].third }, onClick = {
            prefs.edit().also { editor -> options.forEachIndexed { i, option -> editor.putInt(option.first, values[i].toInt()) } }.apply()
            close()
        }) { Text("保存") }
    }, dismissButton = { TextButton(onClick = close) { Text("取消") } })
}
