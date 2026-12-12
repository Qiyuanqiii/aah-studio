package dev.aah.lab

import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException

@Composable
internal fun DeskFiles(project: ProjectSession, enabled: Boolean, select: () -> Unit,
                      open: (String?) -> Unit, forget: () -> Unit) {
    val uri = project.uri
    if (uri == null) {
        DeskOpenProject(select, enabled)
        return
    }
    key(uri) {
        DeskProjectDirectory(uri, project.name, enabled, select, open, forget)
    }
}

@Composable
private fun DeskProjectDirectory(
    uri: Uri,
    projectName: String,
    enabled: Boolean,
    select: () -> Unit,
    open: (String?) -> Unit,
    forget: () -> Unit,
) {
    val context = LocalContext.current
    var directory by rememberSaveable { mutableStateOf("") }
    var refresh by remember(uri, directory) { mutableIntStateOf(0) }
    var requestedAfter by remember(uri, directory, enabled) { mutableStateOf("") }
    var files by remember(uri, directory, enabled) { mutableStateOf(ProjectFilePage(emptyList())) }
    var error by remember(uri, directory) { mutableStateOf("") }
    var loading by remember(uri, directory) { mutableStateOf(true) }
    LaunchedEffect(uri, directory, requestedAfter, refresh, enabled) {
        error = ""
        loading = true
        try {
            val page = runInterruptible(Dispatchers.IO) { AndroidProjectTree(context, uri).browseRepository(directory, requestedAfter) }
            files = if (requestedAfter.isEmpty()) page
                else page.copy(files = (files.files + page.files).distinctBy(ProjectFile::path))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = failure.message ?: "读取工程目录失败"
        } finally {
            loading = false
        }
    }
    val colors = MaterialTheme.colorScheme
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(bottom = 6.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f).padding(end = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StudioMark(StudioSymbol.FolderOpen, Modifier.size(18.dp), colors.primary)
                Text(
                    directory.ifEmpty { projectName.ifBlank { "工程目录" } },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            StudioToolAction(StudioSymbol.Edit, "管理文件", enabled) { open(null) }
            Box {
                StudioToolAction(StudioSymbol.Settings, "目录设置", enabled) { menu = true }
                DropdownMenu(
                    expanded = menu, onDismissRequest = { menu = false },
                    shape = MaterialTheme.shapes.large,
                    containerColor = colors.surface,
                    border = BorderStroke(1.dp, colors.outlineVariant),
                ) {
                    DropdownMenuItem(
                        text = { Text("更换工程") },
                        leadingIcon = { StudioIconTile(StudioSymbol.FolderOpen, size = 28.dp) },
                        modifier = Modifier.padding(horizontal = 4.dp).clip(MaterialTheme.shapes.medium),
                        onClick = {
                            menu = false
                            select()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("移除授权") },
                        leadingIcon = { StudioIconTile(StudioSymbol.Unlink, size = 28.dp) },
                        modifier = Modifier.padding(horizontal = 4.dp).clip(MaterialTheme.shapes.medium),
                        onClick = {
                            menu = false
                            forget()
                        },
                    )
                }
            }
        }
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        } else {
            HorizontalDivider(color = colors.outlineVariant)
        }
        if (error.isNotBlank()) {
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StudioMark(StudioSymbol.Warning, Modifier.size(18.dp), colors.error)
                Text(error, Modifier.weight(1f), color = colors.error, style = MaterialTheme.typography.bodyMedium)
                StudioToolAction(StudioSymbol.Refresh, "重试") { refresh++ }
            }
        }
        key(directory) {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                if (directory.isNotEmpty()) {
                    item {
                        DeskFileRow(
                            "返回上一级", StudioSymbol.Back, enabled && !loading,
                            directory = false,
                            onClick = { directory = directory.substringBeforeLast('/', "") },
                        )
                    }
                }
                if (!loading && error.isBlank() && files.files.isEmpty() && files.after == null) {
                    item {
                        Text(
                            "此目录没有可读文本文件",
                            Modifier.padding(horizontal = 12.dp, vertical = 18.dp),
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                items(files.files, key = ProjectFile::path) { file ->
                    val name = file.path.substringAfterLast('/')
                    val symbol = when {
                        file.directory -> StudioSymbol.Folder
                        name.endsWith(".kt") || name.endsWith(".java") || name.endsWith(".kts") -> StudioSymbol.Code
                        else -> StudioSymbol.File
                    }
                    DeskFileRow(name, symbol, enabled && !loading, file.directory) {
                        if (file.directory) directory = file.path else open(file.path)
                    }
                }
                files.after?.takeUnless { error.isNotEmpty() }?.let { after ->
                    item {
                        StudioToolAction(StudioSymbol.Down, "加载更多", enabled && !loading) { requestedAfter = after }
                    }
                }
            }
        }
    }
}
@Composable
private fun DeskFileRow(
    name: String,
    symbol: StudioSymbol,
    enabled: Boolean,
    directory: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(MaterialTheme.shapes.medium)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StudioIconTile(symbol, accented = directory, enabled = enabled)
        Text(
            name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (directory) StudioMark(StudioSymbol.Chevron, Modifier.size(15.dp), colors.onSurfaceVariant)
    }
    HorizontalDivider(Modifier.padding(start = 54.dp, end = 10.dp), color = colors.outlineVariant.copy(alpha = .68f))
}

@Composable
private fun DeskOpenProject(select: () -> Unit, enabled: Boolean) {
    Box(Modifier.fillMaxSize().padding(bottom = 16.dp), contentAlignment = Alignment.Center) {
        OutlinedButton(onClick = select, enabled = enabled, shape = MaterialTheme.shapes.medium) {
            StudioMark(StudioSymbol.FolderOpen, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("选择工程目录")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeskBuild(project: ProjectSession, enabled: Boolean, screenshot: BuildScreenshot,
                       select: () -> Unit, build: () -> Unit,
                       install: () -> Unit, export: () -> Unit, verify: () -> Unit) {
    if (project.uri == null) {
        DeskOpenProject(select, enabled)
        return
    }
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 2.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Surface(
            color = colors.surface,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                StudioMark(StudioSymbol.Folder, Modifier.size(20.dp), colors.primary)
                Text(project.name.ifBlank { "Android APK" }, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Button(onClick = build, enabled = enabled, shape = MaterialTheme.shapes.medium) {
                    StudioMark(StudioSymbol.Play, Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("构建 APK", maxLines = 1)
                }
            }
        }
        project.apk?.let { apk ->
            val context = LocalContext.current
            val sizeLabel = remember(apk, context) { Formatter.formatShortFileSize(context, apk.file.length()) }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                border = BorderStroke(1.dp, colors.outlineVariant),
                color = colors.surface,
            ) {
                Column {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(11.dp),
                    ) {
                        StudioApkIcon(apk)
                        Column(Modifier.weight(1f)) {
                            Text(
                                apk.applicationId + "-debug.apk",
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis,
                            )
                            Text(
                                "$sizeLabel · 已签名",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider(color = colors.outlineVariant)
                    FlowRow(
                        Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilledTonalButton(onClick = install, enabled = enabled, shape = MaterialTheme.shapes.medium) {
                            ToolButtonLabel(StudioSymbol.Device, "安装 APK")
                        }
                        StudioToolAction(StudioSymbol.Download, "导出 APK", enabled, export)
                        StudioToolAction(StudioSymbol.Eye, "测试应用界面", enabled, verify)
                        StudioToolAction(screenshot.symbol, screenshot.label, enabled, screenshot.toggle)
                    }
                    screenshot.uri?.let { BuildScreenshotImage(it) }
                }
            }
        }
    }
}
