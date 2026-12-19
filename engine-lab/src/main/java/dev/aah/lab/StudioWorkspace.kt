package dev.aah.lab

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioProjects(
    project: ProjectSession, enabled: Boolean, reserved: Boolean, openProject: () -> Unit, createProject: () -> Unit,
    chooseProject: () -> Unit, chooseWorkspace: () -> Unit, forget: (Boolean) -> Unit,
    editor: () -> Unit, build: () -> Unit, onArtifact: () -> Unit,
    privateWorkspace: () -> Unit, onReview: () -> Unit, onGradle: (() -> Unit)?, importSkill: () -> Unit,
    buildSigned: (() -> Unit)? = null,
    onTaskProjects: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val hasProject = project.uri != null
    val hasWorkspace = project.workspaceUri != null
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 516.dp).fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (hasProject) {
                PhoneProjectCard(
                    title = project.name.ifBlank { "Android 工程" },
                    detail = "进入对话", onClick = openProject, enabled = enabled,
                )
                Column {
                    ProjectActionPair { button ->
                        FilledTonalButton(onClick = editor, modifier = button, enabled = enabled, shape = MaterialTheme.shapes.medium) {
                            ToolButtonLabel(StudioSymbol.Files, "工程文件")
                        }
                        StudioButton(onClick = build, modifier = button, enabled = enabled, shape = MaterialTheme.shapes.medium) {
                            ToolButtonLabel(StudioSymbol.Build, "构建 APK")
                        }
                    }
                    StudioToolRow {
                        buildSigned?.let { StudioToolAction(StudioSymbol.Key, "构建签名 APK", enabled, action = it) }
                        StudioToolAction(StudioSymbol.Git, "变更审阅", enabled, action = onReview)
                        onGradle?.let { StudioToolAction(StudioSymbol.History, "Gradle 作业", enabled, action = it) }
                    }
                }
                if (project.apk != null) StudioArtifactCard(project, onArtifact, enabled = enabled)
                HorizontalDivider(color = colors.outlineVariant)
                Column {
                    ToolRow("导入技能", StudioSymbol.Download, importSkill,
                        if (reserved) "任务占用工程，暂时只读" else "SKILL.md 或 ZIP 压缩包", enabled && !reserved)
                    if (onTaskProjects != null) ToolRow(STUDIO_PROJECT_ROSTER, StudioSymbol.Layers, onTaskProjects,
                        "管理主工程和可写的次工程", enabled)
                    ToolRow("更换工程", StudioSymbol.FolderOpen, chooseProject, enabled = enabled)
                    ToolRow("新建工程", StudioSymbol.Plus, createProject, enabled = enabled)
                }
            } else {
                ProjectEntryActions(enabled, chooseProject, createProject)
            }
            HorizontalDivider(color = colors.outlineVariant)
            Column {
                ToolRow("私有工作区", StudioSymbol.Brackets, privateWorkspace, "Kotlin / Java", enabled)
                ToolRow(if (hasWorkspace) "更换工作区" else "选择工作区", StudioSymbol.Workspace, chooseWorkspace,
                    supporting = project.workspaceName.takeIf { hasWorkspace && it.isNotBlank() } ?: "新工程的存放目录",
                    enabled = enabled)
            }
            if (hasProject || hasWorkspace) {
                HorizontalDivider(color = colors.outlineVariant)
                Column {
                    Text("授权管理", Modifier.padding(start = 10.dp).semantics { heading() },
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    StudioToolRow {
                        if (hasProject) RemoveGrantAction("移除工程授权", enabled) { forget(false) }
                        if (hasWorkspace) RemoveGrantAction("移除工作区授权", enabled) { forget(true) }
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoveGrantAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick, enabled = enabled, shape = MaterialTheme.shapes.small,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
    ) {
        ToolButtonLabel(StudioSymbol.Unlink, label)
    }
}

@Composable
internal fun ProjectActionPair(
    modifier: Modifier = Modifier.widthIn(max = 480.dp),
    iconAndPadding: Dp = 48.dp + 16.dp + 6.dp,
    content: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val gap = 10.dp
        val fontSize = MaterialTheme.typography.labelLarge.fontSize
        // Reserve button padding, the icon and its gap, then space for the longer label.
        val buttonWidth = iconAndPadding + with(LocalDensity.current) { fontSize.toDp() * 5 }
        if (maxWidth >= buttonWidth * 2 + gap) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                content(Modifier.weight(1f).heightIn(min = 48.dp))
            }
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
                content(Modifier.fillMaxWidth().heightIn(min = 48.dp))
            }
        }
    }
}

@Composable
internal fun ProjectEntryActions(enabled: Boolean, select: () -> Unit, create: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val native = visual.mode == StudioThemeMode.NATIVE
    Column(Modifier.widthIn(max = 476.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PhoneProjectCard("打开工程", detail = null, onClick = select, enabled = enabled)
        FilledTonalButton(onClick = create, enabled = enabled, shape = MaterialTheme.shapes.medium,
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = if (native) colors.primaryContainer else visual.action,
                contentColor = if (native) colors.onPrimaryContainer else visual.onAction,
            ),
            border = if (native || !enabled) null else BorderStroke(1.dp, visual.actionBorder),
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)
                .then(if (enabled) Modifier.studioInkFrame(MaterialTheme.shapes.medium) else Modifier)) {
            ToolButtonLabel(StudioSymbol.Plus, "新建工程")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StudioArtifactSheet(
    artifact: ProjectApk,
    enabled: Boolean,
    screenshot: BuildScreenshot,
    install: () -> Unit,
    export: () -> Unit,
    verify: () -> Unit,
    dismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    fun choose(action: () -> Unit) {
        dismiss()
        action()
    }
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetMaxWidth = 520.dp,
        containerColor = colors.surface,
        dragHandle = { BottomSheetDefaults.DragHandle(height = 4.dp, color = colors.outline.copy(alpha = .64f)) },
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
        ) {
            ProjectApkActions(artifact, enabled, screenshot,
                install = { choose(install) }, export = { choose(export) }, verify = { choose(verify) })
        }
    }
}

@Composable
internal fun ProjectApkActions(
    artifact: ProjectApk, enabled: Boolean, screenshot: BuildScreenshot,
    install: () -> Unit, export: () -> Unit, verify: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StudioApkIcon(artifact)
        StudioApkLabel(artifact, Modifier.weight(1f).semantics { heading() }, detail = "已签名")
    }
    ProjectActionPair { button ->
        StudioButton(onClick = install, modifier = button, enabled = enabled, shape = MaterialTheme.shapes.medium) {
            ToolButtonLabel(StudioSymbol.Package, "安装 APK")
        }
        OutlinedButton(onClick = export, modifier = button, enabled = enabled, shape = MaterialTheme.shapes.medium) {
            ToolButtonLabel(StudioSymbol.Download, "导出 APK")
        }
    }
    StudioToolAction(StudioSymbol.Eye, "在对话中验收", enabled, action = verify)
    HorizontalDivider(Modifier.padding(top = 10.dp), color = MaterialTheme.colorScheme.outlineVariant)
    StudioToolAction(screenshot.symbol, screenshot.label, enabled, action = screenshot.toggle)
    screenshot.uri?.let { BuildScreenshotImage(it) }
}
