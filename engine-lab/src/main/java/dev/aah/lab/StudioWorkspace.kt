package dev.aah.lab

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal val TaskMode.studioLabel: String get() = when (this) {
    TaskMode.PROJECT -> "Android 工程"
    TaskMode.NEW_PROJECT -> "新建 Android 工程"
    TaskMode.CODE -> "Kotlin / Java 工作区"
    TaskMode.DOCUMENT -> "本地文件"
    TaskMode.DATABASE -> "SQLite 数据库"
    TaskMode.DEVICE -> "设备操作"
    TaskMode.GUI -> "应用界面验收"
}

internal val TaskMode.taskHint: String get() = when (this) {
    TaskMode.PROJECT -> "检查工程，运行测试并构建调试 APK。"
    TaskMode.NEW_PROJECT -> "描述想做的 Android 应用…"
    TaskMode.CODE -> "查看工程文件。如果工程为空，用 Kotlin 写一个乘二函数，添加两个 JUnit 用例并运行。否则运行现有测试。"
    TaskMode.DOCUMENT -> "读取所选文件，概括它的内容。"
    TaskMode.DATABASE -> "列出所选数据库的表名。"
    TaskMode.DEVICE -> "读取这台设备的型号、Android 版本和电量。"
    TaskMode.GUI -> "输入要点击的控件和预期出现的文字…"
}

@Composable
internal fun TaskModePicker(current: TaskMode, select: (TaskMode) -> Unit, close: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val modes = listOf(
        TaskMode.PROJECT, TaskMode.NEW_PROJECT, TaskMode.CODE, TaskMode.DOCUMENT,
        TaskMode.DATABASE, TaskMode.DEVICE, TaskMode.GUI,
    )

    AlertDialog(
        onDismissRequest = close,
        title = { Text("选择任务", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()).selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                for (mode in modes) {
                    val selected = mode == current
                    val background by animateColorAsState(
                        if (selected) colors.primaryContainer else Color.Transparent,
                        spring(stiffness = 700f), label = "task mode highlight",
                    )
                    val tint = if (selected) colors.onPrimaryContainer else colors.onSurface
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(12.dp)).background(background)
                            .selectable(selected = selected, role = Role.RadioButton, onClick = { select(mode) })
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StudioMark(mode.studioSymbol, Modifier.size(21.dp), tint)
                        Text(mode.studioLabel, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                            color = tint)
                        if (selected) StudioMark(StudioSymbol.Check, Modifier.size(17.dp), tint)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("关闭") } },
    )
}

@Composable
internal fun StudioSession(
    mode: TaskMode, title: String, output: String, reply: String, running: Boolean,
    task: String, changeTask: (String) -> Unit, controlsEnabled: Boolean, canSend: Boolean,
    onChooseMode: () -> Unit, onRun: () -> Unit, onCancel: () -> Unit,
    tools: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var expanded by rememberSaveable(title) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 520.dp).fillMaxSize().padding(horizontal = 14.dp)) {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(15.dp),
            ) {
                Surface(
                    onClick = {
                        focus.clearFocus()
                        keyboard?.hide()
                        onChooseMode()
                    },
                    enabled = controlsEnabled,
                    shape = RoundedCornerShape(15.dp),
                    color = colors.primaryContainer,
                    contentColor = colors.onPrimaryContainer,
                ) {
                    Row(
                        Modifier.heightIn(min = 48.dp).padding(horizontal = 13.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StudioMark(mode.studioSymbol, Modifier.size(21.dp))
                        Text(mode.studioLabel, style = MaterialTheme.typography.titleSmall)
                        if (controlsEnabled) StudioMark(StudioSymbol.Down, Modifier.size(15.dp))
                    }
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(17.dp),
                    color = colors.surface,
                    border = BorderStroke(1.dp, colors.outlineVariant),
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) { tools() }
                }
                if (title.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(topStart = 17.dp, topEnd = 17.dp, bottomEnd = 5.dp, bottomStart = 17.dp),
                        color = colors.secondaryContainer,
                        modifier = Modifier.align(Alignment.End).fillMaxWidth(.86f),
                    ) {
                        Text(title, Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (running) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("任务运行中", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                val recent = output.trimEnd().substringAfterLast('\n')
                if ((running || reply.isBlank()) && recent.isNotBlank() && recent != title && recent != reply) {
                    Text(recent, maxLines = 4, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                if (reply.isNotBlank()) {
                    SelectionContainer {
                        Text(reply, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                    }
                }
                if (output.isNotBlank()) {
                    Column(Modifier.fillMaxWidth()) {
                        val angle by animateFloatAsState(if (expanded) 180f else 0f,
                            spring(stiffness = 700f), label = "record disclosure")
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                                .clickable(role = Role.Button) { expanded = !expanded }
                                .padding(horizontal = 5.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            StudioMark(StudioSymbol.History, Modifier.size(20.dp), colors.onSurfaceVariant)
                            Text(if (expanded) "收起执行记录" else "查看执行记录",
                                Modifier.weight(1f), color = colors.onSurface, style = MaterialTheme.typography.titleSmall)
                            StudioMark(StudioSymbol.Down, Modifier.size(17.dp).graphicsLayer { rotationZ = angle },
                                colors.onSurfaceVariant)
                        }
                        AnimatedVisibility(
                            visible = expanded,
                            enter = expandVertically(spring(stiffness = 570f)) + fadeIn(),
                            exit = shrinkVertically(spring(stiffness = 650f)) + fadeOut(),
                        ) {
                            Surface(shape = RoundedCornerShape(13.dp), color = colors.surfaceContainerLow) {
                                SelectionContainer {
                                    Text(output.trimEnd(), Modifier.fillMaxWidth().padding(13.dp),
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
            PhoneComposer(
                value = task,
                onValue = changeTask,
                placeholder = mode.taskHint,
                description = "任务指令",
                sendLabel = when (mode) {
                    TaskMode.NEW_PROJECT -> "创建工程"
                    TaskMode.GUI -> "运行界面验收"
                    else -> "运行任务"
                },
                onSend = onRun,
                modifier = Modifier.fillMaxWidth().padding(top = 5.dp, bottom = 6.dp),
                canSend = controlsEnabled && canSend,
                editable = controlsEnabled,
                onCancel = onCancel.takeIf { running },
                sendSymbol = StudioSymbol.Play,
            )
        }
    }
}

@Composable
internal fun StudioProjects(
    project: ProjectSession, enabled: Boolean, openProject: () -> Unit, createProject: () -> Unit,
    chooseProject: () -> Unit, chooseWorkspace: () -> Unit, forget: (Boolean) -> Unit,
    editor: () -> Unit, build: () -> Unit, install: () -> Unit, export: () -> Unit, verify: () -> Unit,
    privateWorkspace: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val hasProject = project.uri != null
    val hasWorkspace = project.workspaceUri != null
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 520.dp).fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = 19.dp, vertical = 11.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            PhoneProjectCard(
                title = if (hasProject) project.name.ifBlank { "Android 工程" } else "选择工程目录",
                detail = if (hasProject) "进入会话" else null,
                onClick = if (hasProject) openProject else chooseProject,
                enabled = enabled,
            )
            if (hasProject) {
                PhoneActionGroup {
                    PhoneActionRow(StudioSymbol.Files, "工程文件", enabled, editor)
                    HorizontalDivider(Modifier.padding(start = 45.dp), color = colors.outlineVariant)
                    PhoneActionRow(StudioSymbol.Build, "构建 APK", enabled, build)
                    HorizontalDivider(Modifier.padding(start = 45.dp), color = colors.outlineVariant)
                    PhoneActionRow(StudioSymbol.FolderOpen, "更换工程", enabled, chooseProject)
                    HorizontalDivider(Modifier.padding(start = 45.dp), color = colors.outlineVariant)
                    PhoneActionRow(StudioSymbol.Unlink, "移除授权", enabled, { forget(false) })
                }
            }
            project.apk?.let { artifact ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    PhoneSectionTitle("构建产物")
                    Text(artifact.applicationId, Modifier.padding(horizontal = 2.dp),
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    PhoneActionGroup {
                        PhoneActionRow(StudioSymbol.Package, "安装 APK", enabled, install)
                        HorizontalDivider(Modifier.padding(start = 45.dp), color = colors.outlineVariant)
                        PhoneActionRow(StudioSymbol.Download, "导出 APK", enabled, export)
                        HorizontalDivider(Modifier.padding(start = 45.dp), color = colors.outlineVariant)
                        PhoneActionRow(StudioSymbol.Eye, "测试应用界面", enabled, verify)
                    }
                }
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                PhoneSectionTitle(project.workspaceName.ifBlank { "工作区" })
                PhoneActionGroup {
                    PhoneActionRow(StudioSymbol.Plus, "新建工程", enabled, createProject)
                    HorizontalDivider(Modifier.padding(start = 45.dp), color = colors.outlineVariant)
                    PhoneActionRow(StudioSymbol.Workspace, if (hasWorkspace) "更换工作区" else "选择工作区",
                        enabled, chooseWorkspace)
                    if (hasWorkspace) {
                        HorizontalDivider(Modifier.padding(start = 45.dp), color = colors.outlineVariant)
                        PhoneActionRow(StudioSymbol.Unlink, "移除工作区授权", enabled, { forget(true) })
                    }
                    HorizontalDivider(Modifier.padding(start = 45.dp), color = colors.outlineVariant)
                    PhoneActionRow(StudioSymbol.Brackets, "Kotlin / Java 工作区", enabled, privateWorkspace)
                }
            }
        }
    }
}

@Composable
private fun PhoneSectionTitle(title: String) {
    Text(title, Modifier.padding(horizontal = 2.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun PhoneActionGroup(content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(17.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(vertical = 3.dp), content = content)
    }
}

@Composable
private fun PhoneActionRow(symbol: StudioSymbol, label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        StudioMark(symbol, Modifier.size(21.dp),
            if (enabled) colors.primary else colors.onSurface.copy(alpha = .38f))
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = .38f))
        StudioMark(StudioSymbol.Chevron, Modifier.size(15.dp),
            if (enabled) colors.onSurfaceVariant else colors.onSurface.copy(alpha = .38f))
    }
}
