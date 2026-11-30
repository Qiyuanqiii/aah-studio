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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioDeskSession(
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
    onChooseMode: () -> Unit,
    onSettings: () -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onArtifact: () -> Unit,
    onFiles: () -> Unit,
    onSource: (String) -> Unit,
    tools: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    val trace = remember(output, title, reply) {
        val withoutPrompt = if (title.isBlank()) output else output.removePrefix("$title\n")
        if (reply.isBlank()) withoutPrompt.trim()
        else ("\n" + withoutPrompt).replace("\n$reply\n", "\n").trim()
    }
    val response = if (reply.isBlank() && !running && title.startsWith("本机构建 APK · ")) {
        remember(trace) { localBuildReply(trace) }
    } else reply
    val hasProject = (mode == TaskMode.PROJECT || mode == TaskMode.GUI) && project.uri != null
    var previousTitle by rememberSaveable { mutableStateOf(title) }
    LaunchedEffect(title) {
        if (title != previousTitle) {
            scroll.scrollTo(0)
            previousTitle = title
        }
    }

    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(top = 4.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            tools()
            if (title.isNotBlank()) {
                Surface(
                    modifier = Modifier.align(Alignment.End).widthIn(max = 560.dp),
                    shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp, bottomStart = 14.dp, bottomEnd = 5.dp),
                    color = colors.primaryContainer,
                    contentColor = colors.onPrimaryContainer,
                ) {
                    SelectionContainer {
                        Text(
                            title, Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
            if (response.isNotBlank() || running) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(11.dp),
                ) {
                    DeskBrandMark(28.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("AAH", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 2.dp))
                        if (response.isNotBlank()) {
                            SelectionContainer {
                                Text(response, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
                            }
                        }
                    }
                }
            }
            if (trace.isNotBlank() || running) {
                key(title) {
                    var traceExpanded by rememberSaveable { mutableStateOf(false) }
                    DeskTrace(trace, running, traceExpanded) { traceExpanded = !traceExpanded }
                }
            }
            if (hasProject) {
                DeskArtifactCard(project, onArtifact)
                DeskSourceLinks(project, controlsEnabled, onFiles, onSource)
            }
        }
        DeskComposer(
            task, changeTask, mode, model, controlsEnabled, canSend, running,
            onChooseMode, onSettings, onRun, onCancel,
            modifier = Modifier.padding(top = 5.dp, bottom = 12.dp),
        )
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
private fun DeskTrace(trace: String, running: Boolean, expanded: Boolean, toggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val recent = remember(trace) { trace.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty() }
    val statusColor = when {
        running -> colors.primary
        recent.startsWith("任务失败") -> colors.error
        recent.startsWith("任务完成") || recent.startsWith("已生成调试 APK · ") -> colors.tertiary
        else -> colors.onSurfaceVariant
    }
    val turn by animateFloatAsState(if (expanded) 180f else 0f, tween(170), label = "trace disclosure")
    val traceScroll = rememberScrollState()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, colors.outlineVariant),
        color = colors.surfaceContainerLow,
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
                StudioMark(StudioSymbol.Terminal, Modifier.size(19.dp), statusColor)
                Text("执行记录", style = MaterialTheme.typography.labelLarge)
                Text(
                    recent.ifBlank { if (running) "执行中" else "" },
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
private fun DeskComposer(
    task: String,
    changeTask: (String) -> Unit,
    mode: TaskMode,
    model: String,
    controlsEnabled: Boolean,
    canSend: Boolean,
    running: Boolean,
    onChooseMode: () -> Unit,
    onSettings: () -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val textStyle = MaterialTheme.typography.bodyMedium
    val focusManager = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    val stroke by animateColorAsState(
        if (focused) colors.primary else colors.outlineVariant, tween(130), label = "composer focus",
    )
    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, stroke),
    ) {
        Column(Modifier.padding(start = 9.dp, end = 8.dp, top = 11.dp, bottom = 3.dp)) {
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
                                mode.taskHint,
                                style = textStyle,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        input()
                    }
                },
            )
            HorizontalDivider(Modifier.padding(horizontal = 6.dp), color = colors.outlineVariant)
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    DeskComposerOption(
                        mode.studioLabel, mode.studioSymbol, true, controlsEnabled, onChooseMode,
                        Modifier.widthIn(max = 156.dp),
                    )
                    DeskComposerOption(
                        model.ifBlank { "设置模型" }, StudioSymbol.Settings, false, controlsEnabled, onSettings,
                        Modifier.weight(1f, fill = false),
                    )
                }
                val label = when {
                    running -> "取消任务"
                    mode == TaskMode.NEW_PROJECT -> "创建工程"
                    mode == TaskMode.GUI -> "运行界面验收"
                    else -> "运行任务"
                }
                Button(
                    onClick = {
                        if (running) {
                            onCancel()
                        } else {
                            focusManager.clearFocus()
                            onRun()
                        }
                    },
                    enabled = running || (controlsEnabled && canSend),
                    colors = if (running) ButtonDefaults.buttonColors(
                        containerColor = colors.errorContainer, contentColor = colors.onErrorContainer,
                    ) else ButtonDefaults.buttonColors(),
                    shape = RoundedCornerShape(9.dp),
                    contentPadding = PaddingValues(horizontal = 11.dp),
                ) {
                    StudioMark(if (running) StudioSymbol.Stop else StudioSymbol.Send, Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(label, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun DeskComposerOption(
    label: String,
    symbol: StudioSymbol,
    chooser: Boolean,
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
        if (chooser) {
            Spacer(Modifier.width(4.dp))
            StudioMark(StudioSymbol.Down, Modifier.size(13.dp), tint)
        }
    }
}

@Composable
internal fun DeskArtifactCard(project: ProjectSession, onClick: () -> Unit) {
    val artifact = project.apk ?: return
    val context = LocalContext.current
    val sizeLabel = remember(artifact, context) { Formatter.formatShortFileSize(context, artifact.file.length()) }
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        color = colors.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column {
            DeskArtifactCover(project.name.ifBlank { artifact.applicationId })
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                Box(
                    Modifier.size(38.dp).background(colors.primaryContainer, RoundedCornerShape(9.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    StudioMark(StudioSymbol.Package, Modifier.size(21.dp), colors.onPrimaryContainer)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        artifact.applicationId + "-debug.apk",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(sizeLabel, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                Text("查看产物", style = MaterialTheme.typography.labelMedium, color = colors.primary)
                StudioMark(StudioSymbol.Chevron, Modifier.size(14.dp), colors.primary)
            }
        }
    }
}

@Composable
internal fun DeskArtifactCover(projectName: String) {
    Box(
        Modifier.fillMaxWidth().background(
            Brush.horizontalGradient(listOf(Color(0xFF282046), Color(0xFF3A2D70))),
        ),
    ) {
        Canvas(Modifier.matchParentSize()) {
            val pitch = 12.dp.toPx()
            val firstColumn = (size.width * 0.38f / pitch).toInt()
            val lastColumn = (size.width / pitch).toInt()
            for (column in firstColumn..lastColumn) {
                val fade = (column - firstColumn).toFloat() / (lastColumn - firstColumn).coerceAtLeast(1)
                for (row in 0..(size.height / pitch).toInt()) {
                    drawCircle(
                        Color(0xFFB9A6FB).copy(alpha = fade * 0.32f),
                        radius = 0.75.dp.toPx(),
                        center = Offset((column + 0.5f) * pitch, (row + 0.5f) * pitch),
                    )
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 104.dp).padding(start = 17.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    projectName,
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color(0xFFFAF7FF),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            DeskArtifactArtwork(Modifier.width(122.dp).height(80.dp))
        }
    }
}

@Composable
private fun DeskArtifactArtwork(modifier: Modifier) {
    val paperShape = RoundedCornerShape(6.dp)
    Box(modifier) {
        Box(
            Modifier.align(Alignment.TopCenter).offset(x = (-12).dp, y = 4.dp).size(38.dp, 50.dp)
                .rotate(-15f).background(Color(0xFF514373), paperShape)
                .border(1.dp, Color(0xFF9582C7), paperShape),
            contentAlignment = Alignment.Center,
        ) {
            StudioMark(StudioSymbol.File, Modifier.size(21.dp), Color(0xFFD7C8FF))
        }
        Box(
            Modifier.align(Alignment.TopCenter).offset(x = 20.dp, y = 6.dp).size(38.dp, 50.dp)
                .rotate(13f).background(Color(0xFF5D498F), paperShape)
                .border(1.dp, Color(0xFFA28AD3), paperShape),
            contentAlignment = Alignment.Center,
        ) {
            StudioMark(StudioSymbol.Code, Modifier.size(21.dp), Color(0xFFE4D7FF))
        }
        val packageShape = RoundedCornerShape(12.dp)
        Box(
            Modifier.align(Alignment.BottomCenter).size(65.dp, 49.dp)
                .background(Color(0xFF493A76), packageShape)
                .border(1.dp, Color(0xFFAB91E9), packageShape),
            contentAlignment = Alignment.Center,
        ) {
            StudioMark(StudioSymbol.Package, Modifier.size(39.dp), Color(0xFFF2E8FF))
        }
    }
}
