package dev.aah.lab

import android.text.format.Formatter
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioSession(
    mode: TaskMode,
    project: ProjectSession,
    title: String,
    output: String,
    reply: String,
    running: Boolean,
    task: String,
    changeTask: (String) -> Unit,
    controlsEnabled: Boolean,
    model: String?,
    engine: AgentEngineKind,
    resources: List<StudioProjectAction>,
    tools: List<StudioProjectAction>,
    attachments: @Composable () -> Unit,
    onSettings: () -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onArtifact: () -> Unit,
    onSource: (String?) -> Unit,
    onCreate: () -> Unit,
    onOpen: () -> Unit,
    onBuild: () -> Unit,
    onWorkspace: () -> Unit,
    record: StudioTaskRecord?,
    journal: ProjectChangeJournal,
    revision: Int,
    wide: Boolean,
    onReview: () -> Unit,
    inputFocus: FocusRequester,
    progress: @Composable () -> Unit,
) {
    val projectUri = project.uri?.takeIf { mode == TaskMode.PROJECT }
    val blank = title.isBlank() && output.isBlank() && !running
    val files = rememberStudioFiles(projectUri?.takeUnless { blank }, record, journal, running, revision)
    val scroll = key(mode, record?.changeId, title) { rememberScrollState() }
    var selected by rememberSaveable(projectUri, record?.changeId, title) { mutableStateOf<String?>(null) }
    var closed by rememberSaveable(projectUri, record?.changeId, title) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val compact = maxHeight < 400.dp
        val short = maxHeight < 208.dp
        val split = wide && maxWidth >= 750.dp && maxHeight >= 310.dp
        val preview = if (split && !closed && !running) {
            selected?.takeIf { it in files.paths } ?: files.featured
        } else null
        Row(Modifier.widthIn(max = if (preview != null) 1340.dp else if (wide) 740.dp else 536.dp)
            .fillMaxSize().padding(horizontal = if (wide) 0.dp else 16.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(vertical = 10.dp, horizontal = 2.dp),
                    verticalArrangement = if (blank) Arrangement.Center else Arrangement.spacedBy(16.dp),
                ) {
                    if (blank && !short) {
                        StudioStart(mode, project, controlsEnabled, compact, wide,
                            onCreate, onOpen, onFiles = { onSource(null) }, onBuild, onWorkspace)
                    }
                    if (title.isNotBlank()) key(title, record?.changeId) { StudioPrompt(title) }
                    StudioTaskResult(title, output, reply, running, record)
                    progress()
                    if (!blank && projectUri != null && !running) {
                        val apk = project.apk
                        if (apk != null && title.isNotBlank()) {
                            val currentBuild = (apk.changeId != null && apk.changeId == record?.changeId) ||
                                (title.startsWith("本机构建 APK · ") && output.trimEnd().substringAfterLast('\n')
                                    .startsWith("已生成调试 APK · "))
                            StudioArtifactCard(project, onArtifact, current = currentBuild)
                        }
                        StudioProjectFileLinks(files, controlsEnabled, preview, onReview) { path ->
                            if (split && path.isSvg()) {
                                selected = path
                                closed = false
                            } else onSource(path)
                        }
                    }
                    // Keep the input and send controls reachable in very short windows.
                    if (short) StudioUsageStrip(record)
                }
                if (!short) StudioUsageStrip(record)
                StudioComposer(task, changeTask, mode, controlsEnabled, running, resources, tools, attachments,
                    onRun, onCancel, model, engine, onSettings, short, inputFocus,
                    Modifier.padding(top = if (short) 0.dp else 6.dp,
                        bottom = if (short) 2.dp else if (wide) 16.dp else 6.dp))
            }
            if (preview != null && projectUri != null) {
                StudioPreviewPane(projectUri, preview, revision, onClose = { closed = true },
                    onEdit = { onSource(preview) },
                    modifier = Modifier.weight(.91f).fillMaxHeight().padding(bottom = 12.dp))
            }
        }
    }
}

@Composable
private fun StudioTaskResult(title: String, output: String, reply: String, running: Boolean, record: StudioTaskRecord?) {
    val trace = remember(output, title, reply) {
        val withoutPrompt = if (title.isBlank()) output else output.removePrefix("$title\n")
        if (reply.isBlank()) withoutPrompt.trim()
        else ("\n" + withoutPrompt).replace("\n$reply\n", "\n").trim()
    }
    val response = remember(record?.run?.kind, record?.phase, title, reply, running, trace) {
        when {
            record?.run?.kind == RunKind.BUILD && record.phase == RunPhase.DONE ->
                localBuildReply(trace, generated = true)
            record == null && reply.isBlank() && !running && title.startsWith("本机构建 APK · ") ->
                localBuildReply(trace, generated = trace.trimEnd().substringAfterLast('\n').startsWith("已生成调试 APK · "))
            else -> reply
        }
    }
    if (response.isNotBlank()) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            DeskBrandMark(24.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("AAH", style = MaterialTheme.typography.titleSmall)
                StudioReply(response)
            }
        }
    }
    if (trace.isBlank() && !running && record != null && record.status != StudioTaskStatus.COMPLETED) {
        Text(record.endNote ?: when (record.status) {
            StudioTaskStatus.CANCELLED -> "任务已取消"
            StudioTaskStatus.FAILED -> "任务失败"
            else -> "任务已中断"
        }, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
    if (trace.isNotBlank() || running) {
        key(title, record?.changeId) { StudioExecutionRecord(trace, running, record) }
    }
}

private val LocalBuildJUnit = Regex("Tests run: (\\d+), Failures: (\\d+)")

private val LocalFailureCase = Regex("""([^(]+)\(([^)]+)\):.*""")

internal fun StudioTaskRecord.displayTaskNote(fallback: String): String {
    val note = endNote ?: fallback
    if (phase != RunPhase.FAILED || (run?.kind != RunKind.BUILD && run?.kind != RunKind.TEST) ||
        run.log.isBlank() || !note.startsWith("JUnit ")) return note
    val lines = note.lines()
    if (!lines.first().endsWith(" (isolated Android process)")) return note
    val summary = localBuildReply(lines.getOrNull(1).orEmpty(), generated = false)
    if (summary.isBlank()) return note
    val failure = LocalFailureCase.matchEntire(lines.getOrNull(2).orEmpty()) ?: return note
    val (method, type) = failure.destructured
    return "$summary\n" + type.substringAfterLast('.') + "." + method
}

// A failed local run records the test report, then the queue records a bounded copy.
private val LocalJUnitHeader = Regex(
    """(?m)^(?:compile_test · )?(JUnit [^\n]+ \(isolated Android process\)\nTests run: \d+, Failures: \d+)"""
)
private val LocalBuildAttempt = Regex("""第 \d+ 次执行""")

private fun withoutRepeatedTestFailure(attempt: String): String {
    val reports = LocalJUnitHeader.findAll(attempt).toList().takeLast(2)
    if (reports.size != 2) return attempt
    val start = reports.first().groups[1]!!.range.first
    val second = reports.last().range.first
    val original = attempt.substring(start, second).removeSuffix("\n")
    if (original.lineSequence().any(LocalBuildAttempt::matches)) return attempt
    val copy = original.take(STUDIO_FAILURE_LIMIT) + "\n"
    return if (attempt.length - second == copy.length && attempt.endsWith(copy)) attempt.take(second) else attempt
}

internal fun StudioTaskRecord.displayTaskLog(): String {
    val state = run ?: return endNote.orEmpty()
    val log = state.log
    val note = endNote ?: state.reason
    // The task store may have shortened the same queue reason again for endNote.
    val recorded = state.reason.takeIf { it.startsWith(note) } ?: note
    val appendNote = note.isNotBlank() && log != "$recorded\n" && !log.endsWith("\n$recorded\n")
    val body = if (state.kind != RunKind.MODEL && log.contains("JUnit ")) {
        val boundary = "$STUDIO_RETRY_NOTE\n"
        log.split(boundary).joinToString(boundary, transform = ::withoutRepeatedTestFailure)
    } else log
    return if (appendNote) body + note else body
}

internal fun localBuildReply(trace: String, generated: Boolean): String {
    val tests = trace.lineSequence().map { it.trim() }
        .lastOrNull { LocalBuildJUnit.matches(it) || LocalBuildAttempt.matches(it) }
        ?.let(LocalBuildJUnit::matchEntire)
    val count = tests?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val failed = tests?.groupValues?.get(2)?.toIntOrNull() ?: 0
    return when {
        failed > 0 && count == failed -> "$failed 项测试失败。"
        failed > 0 -> "$count 项测试中有 $failed 项失败。"
        generated && count > 0 -> "$count 项测试通过，已生成调试 APK。"
        generated -> "已生成调试 APK。"
        else -> ""
    }
}

@Composable
private fun StudioExecutionRecord(trace: String, running: Boolean, record: StudioTaskRecord?) {
    val colors = MaterialTheme.colorScheme
    val recent = remember(trace) { trace.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty() }
    val phase = record?.phase
    val failed = phase == RunPhase.FAILED || recent.startsWith("任务失败") || recent.startsWith("任务未获批准")
    var reading by rememberSaveable { mutableStateOf(false) }
    val status = phase?.title ?: if (running) "运行中" else "执行记录"
    val detail = when {
        running -> record?.run?.step?.takeIf { it.isNotBlank() } ?: recent
        phase != null && phase != RunPhase.DONE -> record.displayTaskNote(recent)
        else -> ""
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium)
        .clickable(enabled = trace.isNotBlank(), role = Role.Button) { reading = true }
        .padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        StudioMark(if (failed) StudioSymbol.Warning else if (phase == RunPhase.DONE) StudioSymbol.Check
            else StudioSymbol.Terminal, Modifier.size(18.dp), if (failed) colors.error else colors.primary)
        Column(Modifier.weight(1f)) {
            Text(status, style = MaterialTheme.typography.labelLarge, color = if (failed) colors.error else colors.onSurface)
            if (detail.isNotBlank() && detail != status) Text(detail, color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium, maxLines = if (failed) 4 else 2, overflow = TextOverflow.Ellipsis)
        }
        if (trace.isNotBlank()) {
            Text("日志", color = colors.primary, style = MaterialTheme.typography.labelLarge)
            StudioMark(StudioSymbol.Chevron, Modifier.size(14.dp), colors.onSurfaceVariant)
        }
    }
    if (reading) StudioTextDialog("执行日志", StudioSymbol.Terminal, trace, follow = running) { reading = false }
}

@Composable
private fun StudioComposer(
    task: String,
    changeTask: (String) -> Unit,
    mode: TaskMode,
    controlsEnabled: Boolean,
    running: Boolean,
    resources: List<StudioProjectAction>,
    tools: List<StudioProjectAction>,
    attachments: @Composable () -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    model: String?,
    engine: AgentEngineKind,
    onSettings: () -> Unit,
    short: Boolean,
    inputFocus: FocusRequester,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val canSend = controlsEnabled && !running && task.isNotBlank()
    var focused by remember { mutableStateOf(false) }
    val stroke by animateColorAsState(if (focused) colors.primary else colors.outlineVariant,
        tween(150), label = "composer outline")
    val send = {
        if (canSend) {
            focus.clearFocus()
            keyboard?.hide()
            onRun()
        }
    }
    val sendButton: @Composable () -> Unit = {
        val action = when {
            running -> "取消任务"
            model == null -> "连接模型后发送"
            mode == TaskMode.NEW_PROJECT -> "创建工程"
            else -> "发送"
        }
        StudioIconButton(
            if (running) StudioSymbol.Stop else StudioSymbol.Send, action,
            when { running -> colors.error; canSend -> colors.onPrimary; else -> colors.onSurfaceVariant },
            when { running -> colors.errorContainer; canSend -> colors.primary; else -> colors.surfaceContainer },
            onClick = if (running) onCancel else send, enabled = running || canSend,
        )
    }
    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, stroke),
        shadowElevation = if (focused) 3.dp else 1.dp,
    ) {
        Box(Modifier.padding(horizontal = 6.dp, vertical = if (short) 2.dp else 5.dp)) {
            Column {
                if (!short) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) { attachments() }
                Row(Modifier.fillMaxWidth().weight(1f, fill = false), verticalAlignment = Alignment.CenterVertically) {
                    if (short) {
                        Spacer(Modifier.width(48.dp))
                        Row(Modifier.widthIn(max = 132.dp).horizontalScroll(rememberScrollState())) { attachments() }
                    }
                    BasicTextField(
                        value = task,
                        onValueChange = changeTask,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).focusRequester(inputFocus).onFocusChanged { focused = it.hasFocus }
                            .semantics { contentDescription = "任务指令" },
                        enabled = controlsEnabled,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                        maxLines = if (short) 2 else 5,
                        cursorBrush = SolidColor(colors.primary),
                        decorationBox = { input ->
                            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .padding(horizontal = if (short) 4.dp else 12.dp, vertical = 9.dp),
                                contentAlignment = Alignment.CenterStart) {
                                if (task.isEmpty()) {
                                    Text(when (mode) {
                                        TaskMode.NEW_PROJECT -> "描述你想做的 Android 应用"
                                        TaskMode.PROJECT -> "描述要修改的功能"
                                        else -> "输入开发需求"
                                    }, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                input()
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                    )
                    if (short) sendButton()
                }
                if (!short) BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val width = maxWidth / LocalDensity.current.fontScale
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Spacer(Modifier.width(48.dp))
                        val label = when {
                            model == null -> "连接模型"
                            width < 376.dp -> engine.title
                            else -> "${engine.title} · $model"
                        }
                        Box(Modifier.weight(1f)) {
                            Row(
                                Modifier.heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium)
                                    .clickable(enabled = controlsEnabled, role = Role.Button, onClickLabel = "设置模型") {
                                        focus.clearFocus()
                                        keyboard?.hide()
                                        onSettings()
                                    }.padding(horizontal = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val tint = if (model == null) colors.primary else colors.onSurfaceVariant
                                if (model == null) StudioMark(StudioSymbol.Key, Modifier.size(17.dp), tint)
                                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, color = tint,
                                    style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        if (tools.isNotEmpty()) StudioActionMenu(tools, controlsEnabled) { open ->
                            if (width > 298.dp) {
                                TextButton(onClick = open, enabled = controlsEnabled, contentPadding = PaddingValues(horizontal = 9.dp)) {
                                    StudioMark(StudioSymbol.Terminal, Modifier.size(18.dp), colors.onSurfaceVariant)
                                    Spacer(Modifier.width(6.dp))
                                    Text("工具", color = colors.onSurfaceVariant)
                                }
                            } else StudioIconButton(StudioSymbol.Terminal, "工具", enabled = controlsEnabled, onClick = open)
                        }
                        sendButton()
                    }
                }
            }
            // Keep a single anchor attached while the IME changes the composer layout.
            val anchor = if (short) Alignment.CenterStart else Alignment.BottomStart
            StudioActionMenu(resources, controlsEnabled, Modifier.align(anchor)) { open ->
                StudioIconButton(StudioSymbol.Plus, "添加附件", onClick = open, enabled = controlsEnabled)
            }
        }
    }
}

@Composable
internal fun StudioArtifactCard(project: ProjectSession, onClick: () -> Unit, current: Boolean = false) {
    val artifact = project.apk ?: return
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "查看构建产物" },
        color = colors.surface,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                StudioApkIcon(artifact)
                StudioApkLabel(artifact, Modifier.weight(1f), detail = if (current) "本次构建" else "工程最近构建")
                StudioMark(StudioSymbol.Chevron, Modifier.size(14.dp), colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun StudioApkLabel(artifact: ProjectApk, modifier: Modifier, detail: String? = null) {
    val context = LocalContext.current
    val size = remember(artifact, context) { Formatter.formatShortFileSize(context, artifact.file.length()) }
    Column(modifier) {
        Text(
            artifact.applicationId + "-debug.apk",
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        Text(listOfNotNull(detail, size).joinToString(" · "), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
