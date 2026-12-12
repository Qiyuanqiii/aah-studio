package dev.aah.lab

import android.text.format.Formatter
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
    canSend: Boolean,
    model: String,
    resources: List<StudioProjectAction>,
    attachments: @Composable () -> Unit,
    onSettings: () -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onArtifact: () -> Unit,
    onSource: (String) -> Unit,
    record: StudioTaskRecord?,
    journal: ProjectChangeJournal,
    revision: Int,
    wide: Boolean,
    onReview: () -> Unit,
    progress: @Composable () -> Unit,
) {
    val projectUri = project.uri?.takeIf { mode == TaskMode.PROJECT }
    val blank = title.isBlank() && output.isBlank() && !running
    val files = rememberStudioFiles(projectUri?.takeUnless { blank }, record, journal, running, revision)
    val fieldLabel = if (mode == TaskMode.NEW_PROJECT) "创建工程" else "运行任务"
    val hint = if (mode == TaskMode.NEW_PROJECT) "描述想做的 Android 应用…" else "给 AAH 一条指令"
    val scroll = key(mode, record?.changeId, title) { rememberScrollState() }
    var selected by rememberSaveable(projectUri, record?.changeId, title) { mutableStateOf<String?>(null) }
    var closed by rememberSaveable(projectUri, record?.changeId, title) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val split = wide && maxWidth >= 750.dp && maxHeight >= 310.dp
        val preview = if (split && !closed && !running) {
            selected?.takeIf { it in files.paths } ?: files.featured
        } else null
        Row(Modifier.widthIn(max = if (preview != null) 1340.dp else if (wide) 820.dp else 520.dp)
            .fillMaxSize().padding(horizontal = if (wide) 0.dp else 14.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(vertical = 10.dp, horizontal = 2.dp),
                    verticalArrangement = if (blank) Arrangement.Center else Arrangement.spacedBy(16.dp),
                ) {
                    if (blank) {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            DeskBrandMark(38.dp)
                            Text(if (mode == TaskMode.NEW_PROJECT) "想做一个什么应用？" else "今天想做什么？",
                                style = MaterialTheme.typography.titleLarge)
                        }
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
                }
                val padding = Modifier.padding(top = 5.dp, bottom = 12.dp)
                if (wide) {
                    StudioComposer(task, changeTask, mode, controlsEnabled, canSend, running, resources, attachments,
                        onRun, onCancel, padding, model, onSettings)
                } else {
                    attachments()
                    PhoneComposer(task, changeTask, onRun, padding.fillMaxWidth(), controlsEnabled && canSend,
                        resources, controlsEnabled, running, onCancel, fieldLabel, "任务指令", hint)
                }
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
    val response = remember(title, reply, running, trace) {
        if (reply.isBlank() && !running && title.startsWith("本机构建 APK · ")) localBuildReply(trace)
        else reply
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
        var expanded by rememberSaveable(title) { mutableStateOf(false) }
        StudioExecutionRecord(trace, running, expanded) { expanded = !expanded }
    }
}

private val LocalBuildJUnit = Regex("Tests run: (\\d+), Failures: (\\d+)")

private fun localBuildReply(trace: String): String {
    val generated = trace.substringAfterLast('\n').startsWith("已生成调试 APK · ")
    val tests = trace.lineSequence().mapNotNull { LocalBuildJUnit.matchEntire(it.trim()) }.lastOrNull()
    val count = tests?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val failed = tests?.groupValues?.get(2)?.toIntOrNull() ?: 0
    return when {
        failed > 0 -> "$count 项测试中有 $failed 项失败。"
        generated && count > 0 -> "$count 项测试通过，已生成调试 APK。"
        generated -> "已生成调试 APK。"
        else -> ""
    }
}

@Composable
private fun StudioExecutionRecord(trace: String, running: Boolean, expanded: Boolean, toggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val recent = remember(trace) { trace.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty() }
    val (statusSymbol, statusColor) = when {
        running -> StudioSymbol.Terminal to colors.primary
        recent.startsWith("任务失败") || recent.startsWith("任务未获批准") || recent.startsWith("任务中断") ->
            StudioSymbol.Warning to colors.error
        recent.startsWith("任务完成") || recent.startsWith("已生成调试 APK · ") ->
            StudioSymbol.Check to colors.primary
        else -> StudioSymbol.Terminal to colors.onSurfaceVariant
    }
    val turn by animateFloatAsState(if (expanded) 180f else 0f, tween(170), label = "trace disclosure")
    val traceScroll = rememberScrollState()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, colors.outlineVariant),
        color = colors.surface,
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable(enabled = trace.isNotBlank(), role = Role.Button, onClick = toggle)
                    .semantics { if (trace.isNotBlank()) stateDescription = if (expanded) "已展开" else "已折叠" }
                    .padding(horizontal = 13.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StudioMark(statusSymbol, Modifier.size(19.dp), statusColor)
                Text(if (running) "任务运行中" else "执行记录", style = MaterialTheme.typography.labelLarge)
                Text(
                    recent,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = colors.onSurfaceVariant,
                )
                if (trace.isNotBlank()) {
                    StudioMark(StudioSymbol.Down, Modifier.size(15.dp).rotate(turn), colors.onSurfaceVariant)
                }
            }
            AnimatedVisibility(
                visible = expanded && trace.isNotBlank(),
                enter = expandVertically(tween(190)) + fadeIn(tween(140)),
                exit = shrinkVertically(tween(150)) + fadeOut(tween(95)),
            ) {
                Column {
                    HorizontalDivider(color = colors.outlineVariant)
                    Box(
                        Modifier.fillMaxWidth().heightIn(max = 264.dp)
                            .background(colors.surface).verticalScroll(traceScroll),
                    ) {
                        SelectionContainer {
                            Text(
                                trace,
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StudioComposer(
    task: String,
    changeTask: (String) -> Unit,
    mode: TaskMode,
    controlsEnabled: Boolean,
    canSend: Boolean,
    running: Boolean,
    resources: List<StudioProjectAction>,
    attachments: @Composable () -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    model: String = "",
    onSettings: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val textStyle = MaterialTheme.typography.bodyMedium
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val run = {
        focusManager.clearFocus()
        keyboard?.hide()
        onRun()
    }
    var focused by remember { mutableStateOf(false) }
    val stroke by animateColorAsState(
        if (focused) colors.primary else colors.outlineVariant, tween(130), label = "composer focus",
    )
    Surface(
        modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surface,
        border = BorderStroke(1.dp, stroke),
    ) {
        Column(Modifier.padding(start = 10.dp, end = 10.dp, top = 12.dp, bottom = 6.dp)) {
            attachments()
            BasicTextField(
                value = task,
                onValueChange = changeTask,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp)
                    .onFocusChanged { focused = it.hasFocus }
                    .semantics { contentDescription = "任务指令" },
                enabled = controlsEnabled,
                textStyle = textStyle.copy(color = colors.onSurface),
                minLines = 1,
                maxLines = 4,
                cursorBrush = SolidColor(colors.primary),
                decorationBox = { input ->
                    Box(Modifier.fillMaxWidth().heightIn(min = 32.dp)) {
                        if (task.isEmpty()) {
                            Text(
                                if (mode == TaskMode.NEW_PROJECT) "描述想做的 Android 应用…" else "给助手一条指令…",
                                style = textStyle,
                                color = colors.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        input()
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (controlsEnabled && canSend) run() }),
            )
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val widthForText = maxWidth / LocalDensity.current.fontScale
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        StudioResourcesButton(resources, controlsEnabled) {
                            focusManager.clearFocus()
                            keyboard?.hide()
                        }
                        if (onSettings != null && widthForText >= 240.dp) {
                            StudioComposerOption(
                                model.ifBlank { "设置模型" }, StudioSymbol.Settings, controlsEnabled, onSettings,
                                Modifier.weight(1f, fill = false).widthIn(max = 210.dp),
                            )
                        }
                    }
                    val label = when {
                        running -> "取消任务"
                        mode == TaskMode.NEW_PROJECT -> "创建工程"
                        else -> "运行任务"
                    }
                    StudioIconButton(
                        if (running) StudioSymbol.Stop else StudioSymbol.Send, label,
                        when { running -> colors.error; canSend -> colors.onPrimary; else -> colors.primary },
                        when { running -> colors.errorContainer; canSend -> colors.primary; else -> colors.primaryContainer },
                        onClick = if (running) onCancel else run, enabled = running || (controlsEnabled && canSend),
                    )
                }
            }
        }
    }
}

@Composable
private fun StudioComposerOption(
    label: String,
    symbol: StudioSymbol,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val tint = colors.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.5f)
    TextButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = RoundedCornerShape(8.dp),
        contentPadding = PaddingValues(horizontal = 6.dp),
    ) {
        StudioMark(symbol, Modifier.size(16.dp), tint)
        Spacer(Modifier.width(5.dp))
        Text(
            label, Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.labelMedium, color = tint,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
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
