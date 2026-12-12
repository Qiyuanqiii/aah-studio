package dev.aah.lab

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioProjects(
    project: ProjectSession, enabled: Boolean, openProject: () -> Unit, createProject: () -> Unit,
    chooseProject: () -> Unit, chooseWorkspace: () -> Unit, forget: (Boolean) -> Unit,
    editor: () -> Unit, build: () -> Unit, onArtifact: () -> Unit,
    privateWorkspace: () -> Unit, onTasks: () -> Unit, onLibrary: () -> Unit,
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
            PhoneActionGroup {
                ToolRow("任务中心", StudioSymbol.History, onClick = onTasks)
                ToolRow("作品库", StudioSymbol.Layers, onClick = onLibrary)
            }
            PhoneProjectCard(
                title = if (hasProject) project.name.ifBlank { "Android 工程" } else "选择工程目录",
                detail = if (hasProject) "进入会话" else null,
                onClick = if (hasProject) openProject else chooseProject,
                enabled = enabled,
            )
            if (project.apk != null) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    PhoneSectionTitle("构建产物")
                    StudioArtifactCard(project, onArtifact)
                }
            }
            if (hasProject) {
                PhoneActionGroup {
                    ToolRow("工程文件", StudioSymbol.Files, onClick = editor, enabled = enabled)
                    HorizontalDivider(Modifier.padding(start = 52.dp), color = colors.outlineVariant)
                    ToolRow("构建 APK", StudioSymbol.Build, onClick = build, enabled = enabled)
                    HorizontalDivider(Modifier.padding(start = 52.dp), color = colors.outlineVariant)
                    ToolRow("更换工程", StudioSymbol.FolderOpen, onClick = chooseProject, enabled = enabled)
                    HorizontalDivider(Modifier.padding(start = 52.dp), color = colors.outlineVariant)
                    ToolRow("移除授权", StudioSymbol.Unlink, onClick = { forget(false) }, enabled = enabled)
                }
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                PhoneSectionTitle(project.workspaceName.ifBlank { "工作区" })
                PhoneActionGroup {
                    ToolRow("新建工程", StudioSymbol.Plus, onClick = createProject, enabled = enabled)
                    HorizontalDivider(Modifier.padding(start = 52.dp), color = colors.outlineVariant)
                    ToolRow(if (hasWorkspace) "更换工作区" else "选择工作区", StudioSymbol.Workspace,
                        onClick = chooseWorkspace, enabled = enabled)
                    if (hasWorkspace) {
                        HorizontalDivider(Modifier.padding(start = 52.dp), color = colors.outlineVariant)
                        ToolRow("移除工作区授权", StudioSymbol.Unlink, onClick = { forget(true) }, enabled = enabled)
                    }
                    HorizontalDivider(Modifier.padding(start = 52.dp), color = colors.outlineVariant)
                    ToolRow("Kotlin / Java 工作区", StudioSymbol.Brackets, onClick = privateWorkspace, enabled = enabled)
                }
            }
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
            Row(
                Modifier.fillMaxWidth().padding(bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StudioApkIcon(artifact)
                StudioApkLabel(artifact, Modifier.weight(1f).semantics { heading() })
            }
            HorizontalDivider(color = colors.outlineVariant)
            ToolRow("导出 APK", StudioSymbol.Download, onClick = { choose(export) }, enabled = enabled)
            ToolRow("测试应用界面", StudioSymbol.Eye, onClick = { choose(verify) }, enabled = enabled)
            ToolRow(screenshot.label, screenshot.symbol, onClick = screenshot.toggle, enabled = enabled)
            screenshot.uri?.let { BuildScreenshotImage(it) }
            Button(
                onClick = { choose(install) },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.large,
            ) {
                StudioMark(StudioSymbol.Package, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("安装 APK")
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
        shape = MaterialTheme.shapes.large,
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(4.dp), content = content)
    }
}
