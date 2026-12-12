package dev.aah.lab

import android.app.NotificationManager
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun studioTime(time: Long) = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(time))

@Composable
internal fun StudioPageFrame(title: String, back: () -> Unit, actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit) {
    BackHandler(enabled = LocalStudioActive.current, onBack = back)
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Box(Modifier.safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 1100.dp).fillMaxSize().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = back) { StudioMark(StudioSymbol.Back, description = "返回") }
                    Text(title, Modifier.weight(1f), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    actions()
                }
                content()
            }
        }
    }
}

@Composable
internal fun TaskCenter(queue: StudioQueue, records: List<StudioTaskRecord>, id: String,
    select: (String) -> Unit, close: () -> Unit, notifications: () -> Unit, version: (String) -> Unit, open: (StudioTaskRecord) -> Unit) {
    val selected = records.find { it.changeId == id }
    var group by rememberSaveable { mutableIntStateOf(selected?.phase?.group ?: records.minOfOrNull { it.phase.group } ?: 0) }
    LaunchedEffect(selected?.phase) { selected?.let { group = it.phase.group } }
    var budget by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    StudioPageFrame("任务中心", { if (id.isEmpty()) close() else select("") }, actions = {
        if (Build.VERSION.SDK_INT >= 33 && !context.getSystemService(NotificationManager::class.java).areNotificationsEnabled())
            TextButton(onClick = notifications) { Text("开启通知") }
        TextButton(onClick = { budget = true }) { Text("预算") }
    }) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 740.dp
            val lists = List(3) { key(it) { rememberLazyListState() } }
            val groups = remember(records) { records.sortedByDescending { it.updatedAtMillis }.groupBy { it.phase.group } }
            val current = selected ?: groups[group]?.firstOrNull()?.takeIf { wide }
            StudioListDetail(wide, 350.dp, current?.changeId, "task detail", list = {
                Column(Modifier.fillMaxSize()) {
                    StudioChoices(listOf("执行中", "等我处理", "已结束"), group) {
                        if (it != group) { group = it; select("") }
                    }
                    StudioSwitch(group, "task groups", order = { it }) { index ->
                        val rows = groups[index].orEmpty()
                        if (rows.isEmpty()) {
                            Text(listOf("暂无排队或运行中的任务", "暂无待处理任务", "暂无已结束任务")[index],
                                Modifier.padding(18.dp), color = colors.onSurfaceVariant)
                        } else LazyColumn(state = lists[index]) {
                            items(rows, key = { it.changeId }) { item ->
                                val focused = current?.changeId == item.changeId
                                val highlight by animateColorAsState(if (focused) colors.primaryContainer else colors.surface,
                                    tween(155), label = "selected task")
                                Surface(selected = focused, onClick = { select(item.changeId) },
                                    shape = MaterialTheme.shapes.large, color = highlight) {
                                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Text(item.task, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(item.phase.title, color = colors.primary, style = MaterialTheme.typography.labelMedium)
                                            Text(item.run?.project.orEmpty(), Modifier.weight(1f), maxLines = 1,
                                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                                            Text(remember(item.updatedAtMillis) { studioTime(item.updatedAtMillis) },
                                                style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }) { changeId ->
                records.find { it.changeId == changeId }?.let { TaskDetail(it, queue, version, open, select) }
            }
        }
    }
    if (budget) BudgetDialog { budget = false }
}

@Composable
private fun TaskDetail(item: StudioTaskRecord, queue: StudioQueue, version: (String) -> Unit,
    open: (StudioTaskRecord) -> Unit, select: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val run = item.run
    val id = item.changeId
    val active by queue.active.collectAsState()
    var strict by rememberSaveable { mutableStateOf(false) }
    var logs by rememberSaveable { mutableStateOf(false) }
    val app = LocalContext.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(item.phase.title, color = colors.primary, style = MaterialTheme.typography.titleMedium)
        Text(item.task, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(listOfNotNull(run?.project, item.scope.model.ifBlank { null }, studioTime(item.updatedAtMillis)).joinToString(" · "),
            color = colors.onSurfaceVariant)
        val reason = item.endNote ?: run?.reason.orEmpty()
        if (reason.isNotBlank()) Text(reason)
        if (run != null) {
            run.fact("criteria")?.let { Text(it) }
            run.fact("preflight")?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
            run.fact("plan")?.let { plan ->
                var expanded by rememberSaveable { mutableStateOf(false) }
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起计划" else "开发计划") }
                StudioDisclosure(expanded) { Text(plan) }
            }
            if (run.step.isNotBlank() && run.step != reason && !run.step.startsWith("Codex 进程已退出")) Text(run.step, fontWeight = FontWeight.Medium)
            val seconds = run.elapsed / 1000
            if (run.attempt > 0) Text("第 ${run.attempt} 次执行   ${seconds / 60} 分 ${seconds % 60} 秒 / ${run.minutes} 分钟", style = MaterialTheme.typography.bodyMedium)
            if (run.kind == RunKind.MODEL) Text("模型请求 ${run.requests} / ${run.limit}   修复 ${run.repairs} / ${run.rounds}" +
                if (run.tokens > 0) "   ${run.tokens} tokens" else "")
            if (!item.phase.ended) {
                val battery = app.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val thermal = app.getSystemService(PowerManager::class.java).currentThermalStatus
                Text(listOfNotNull(if (battery in 0..100) "电量 $battery%" else null,
                    listOf("温度正常", "轻微发热", "中度发热", "严重发热", "温度过高", "紧急降温", "即将关机").getOrNull(thermal))
                    .joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
            }
            if (item.phase.group == 1 && active?.record?.changeId != id && run.kind == RunKind.MODEL && run.approval != ApprovalMode.REQUEST)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = strict, onCheckedChange = { strict = it })
                    Text("后续操作改为请求审批")
                }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item.phase == RunPhase.ACTIVE || item.phase == RunPhase.QUEUED)
                    Button(onClick = { queue.pause(id) }) { Text("暂停") }
                if (item.phase.group == 1 && item.status == StudioTaskStatus.RUNNING && active?.record?.changeId != id) {
                    val extra = item.phase == RunPhase.BUDGET
                    Button(onClick = { queue.resume(id, strict, extra) }) {
                        Text(if (extra) "增加 24 次请求、12 分钟及 1 次修复" else "核对并继续")
                    }
                }
                if (item.status == StudioTaskStatus.FAILED && !item.hasTurnAttachments && run.pending.isEmpty())
                    Button(onClick = { queue.retry(item)?.let(select) }) { Text("重试") }
                run.fact("retryOf")?.let { prior ->
                    OutlinedButton(onClick = { select(prior) }) { Text("上次执行") }
                }
                if (item.status == StudioTaskStatus.RUNNING) OutlinedButton(onClick = { queue.cancel(id) }) { Text("取消任务") }
                OutlinedButton(onClick = { open(item) }) { Text("回到会话") }
            }
        } else OutlinedButton(onClick = { open(item) }) { Text("回到会话") }
        val linked by produceState(false, id, item.phase) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                queue.library.list().any { it.change == id }
            }
        }
        if (linked) ToolRow("查看作品版本", StudioSymbol.Layers, { version(id) })
        if (!item.agentProgress.isEmpty && (run?.fact("plan") == null || item.agentProgress.todos.isNotEmpty() ||
            item.hasAgentInteraction)) StudioAgentProgress(null, item)
        run?.executed?.values?.distinct()?.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (run?.log?.isNotBlank() == true) {
            HorizontalDivider(color = colors.outlineVariant)
            TextButton(onClick = { logs = !logs }) { Text(if (logs) "收起日志" else "执行日志") }
            StudioDisclosure(logs) { SelectionContainer { Text(run.log, style = MaterialTheme.typography.bodySmall) } }
        }
    }
}

@Composable
private fun BudgetDialog(close: () -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("studio-budget", Context.MODE_PRIVATE)
    val options = listOf(Triple("requests", 48, 1..240), Triple("minutes", 30, 1..180), Triple("repairs", 3, 0..12))
    val values = remember { options.map { prefs.getInt(it.first, it.second).toString() }.toMutableStateList() }
    AlertDialog(onDismissRequest = close, title = { Text("新任务预算") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            options.forEachIndexed { i, (_, _, range) ->
                OutlinedTextField(values[i], { values[i] = it }, singleLine = true,
                    isError = values[i].toIntOrNull() !in range, label = { Text(listOf("模型请求次数", "有效运行分钟", "修复次数")[i] + " ($range)") })
            }
            Text("每回合最多 24 次模型请求、48 次工具调用，最长 12 分钟。单次输出上限随模型设置。")
        }
    }, confirmButton = {
        Button(enabled = options.indices.all { values[it].toIntOrNull() in options[it].third }, onClick = {
            prefs.edit().also { editor -> options.forEachIndexed { i, option -> editor.putInt(option.first, values[i].toInt()) } }.apply()
            close()
        }) { Text("保存") }
    }, dismissButton = { TextButton(onClick = close) { Text("取消") } })
}
