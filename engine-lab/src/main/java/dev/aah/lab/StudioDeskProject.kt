package dev.aah.lab

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

@Composable
internal fun DeskFiles(project: ProjectSession, enabled: Boolean, reserved: Boolean, select: () -> Unit,
                      open: (String?) -> Unit, forget: () -> Unit,
                      createProject: () -> Unit, onReview: () -> Unit, importSkill: () -> Unit, refreshKey: Int = 0,
                      onTaskProjects: (() -> Unit)? = null) {
    val uri = project.uri
    if (uri == null) {
        DeskOpenProject(enabled, select, createProject)
        return
    }
    key(uri) {
        DeskProjectDirectory(uri, enabled, reserved, select, open, forget, createProject, onReview, importSkill, refreshKey,
            onTaskProjects)
    }
}

@Composable
private fun DeskProjectDirectory(
    uri: Uri,
    enabled: Boolean,
    reserved: Boolean,
    select: () -> Unit,
    open: (String?) -> Unit,
    forget: () -> Unit,
    createProject: () -> Unit,
    onReview: () -> Unit,
    importSkill: () -> Unit,
    refreshKey: Int,
    onTaskProjects: (() -> Unit)?,
) {
    val context = LocalContext.current
    var directory by rememberSaveable { mutableStateOf("") }
    val trail = remember(uri) { ProjectDirectoryTrail() }
    var returning by remember(directory) { mutableStateOf(trail.position(directory)) }
    val listState = key(directory) { rememberLazyListState() }
    var refresh by remember(uri, directory) { mutableIntStateOf(0) }
    var requestedPages by rememberSaveable(directory) { mutableIntStateOf(returning?.pages ?: 1) }
    var loadedPages by remember(directory, refreshKey) { mutableIntStateOf(0) }
    var files by remember(directory) { mutableStateOf(ProjectFilePage(emptyList())) }
    var error by remember(uri, directory) { mutableStateOf("") }
    var loading by remember(uri, directory) { mutableStateOf(true) }
    LaunchedEffect(uri, directory, requestedPages, refresh, refreshKey) {
        error = ""
        loading = true
        try {
            // Keep the displayed rows and scroll anchor until all previously requested pages are fresh.
            val target = directory
            val current = if (loadedPages == 0) ProjectFilePage(emptyList()) else files
            val pending = requestedPages - loadedPages
            files = runInterruptible(Dispatchers.IO) {
                val tree = AndroidProjectTree(context, uri)
                readProjectDirectoryPages(target, pending, current) { path, after ->
                    tree.browseRepository(path, after, includeArchives = true, includeMedia = true)
                }
            }
            loadedPages = requestedPages
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            if (loadedPages == 0) files = ProjectFilePage(emptyList())
            error = failure.message ?: "读取工程目录失败"
        } finally {
            loading = false
        }
    }
    LaunchedEffect(directory) { trail.arrived(directory) }
    LaunchedEffect(directory, loadedPages) {
        val position = returning ?: return@LaunchedEffect
        if (loadedPages > 0) {
            val header = if (directory.isEmpty()) 1 else 0
            listState.scrollToItem(position.indexIn(files.files, header), position.offset)
            returning = null
        }
    }
    val colors = MaterialTheme.colorScheme
    val active = enabled && LocalStudioActive.current
    var menu by remember(active) { mutableStateOf(false) }
    fun up() { directory = directory.substringBeforeLast('/', "") }
    BackHandler(enabled = active && !menu && directory.isNotEmpty(), onBack = ::up)
    Column(Modifier.fillMaxSize().padding(bottom = 6.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val labelSize = MaterialTheme.typography.labelLarge.fontSize
            // Back/settings, two icons and spacing, plus nine label and eight path characters.
            val compactTools = maxWidth < 202.dp + with(LocalDensity.current) { labelSize.toDp() * 17 }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (directory.isNotEmpty()) {
                    StudioIconButton(StudioSymbol.Back, "返回上一级", enabled = enabled, onClick = ::up)
                } else StudioMark(StudioSymbol.FolderOpen, Modifier.size(18.dp), colors.primary)
                Text(
                    directory.ifEmpty { "根目录" }, Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                )
                if (compactTools) {
                    StudioIconButton(StudioSymbol.Edit, "文件编辑器", enabled = enabled, onClick = { open(null) })
                    StudioIconButton(StudioSymbol.Git, "变更审阅", enabled = enabled, onClick = onReview)
                } else {
                    StudioToolAction(StudioSymbol.Edit, "文件编辑器", enabled) { open(null) }
                    StudioToolAction(StudioSymbol.Git, "变更审阅", enabled, action = onReview)
                }
                Box {
                    StudioIconButton(StudioSymbol.Settings, "目录设置", enabled = enabled,
                        onClick = { menu = true }, modifier = Modifier.studioMenuState(menu && active))
                    DropdownMenu(
                        expanded = menu && active, onDismissRequest = { menu = false },
                        shape = MaterialTheme.shapes.large,
                        containerColor = colors.surface,
                        border = BorderStroke(1.dp, colors.outlineVariant),
                    ) {
                        StudioMenuItems(listOf(
                            StudioProjectAction(StudioSymbol.FolderOpen, "更换工程", run = select),
                            StudioProjectAction(StudioSymbol.Plus, "新建工程", run = createProject),
                            StudioProjectAction(StudioSymbol.Unlink, "移除工程授权", startsGroup = true, run = forget),
                        )) { action ->
                            if (menu && active) {
                                menu = false
                                action.run()
                            }
                        }
                    }
                }
            }
        }
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        } else {
            HorizontalDivider(color = colors.outlineVariant)
        }
        key(directory) {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f), state = listState,
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                if (directory.isEmpty()) item {
                    if (onTaskProjects != null) ToolRow(STUDIO_PROJECT_ROSTER, StudioSymbol.Layers, onTaskProjects,
                        "管理主工程和可写的次工程", enabled)
                    ToolRow("导入技能", StudioSymbol.Download, importSkill,
                        if (reserved) "任务占用工程，暂时只读" else "SKILL.md 或 ZIP 压缩包", enabled && !reserved)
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
                    ProjectFileRow(file, enabled && !loading) {
                        if (file.directory) {
                            val index = listState.firstVisibleItemIndex
                            val row = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? String
                            trail.descend(directory, ProjectDirectoryPosition(loadedPages, index,
                                listState.firstVisibleItemScrollOffset, row))
                            directory = file.path
                        } else open(file.path)
                    }
                }
                if (error.isNotBlank()) {
                    item {
                        ToolNotice(error, error = true)
                        StudioToolAction(StudioSymbol.Refresh, "重试", enabled && !loading) { refresh++ }
                    }
                } else if (files.after != null) {
                    item {
                        StudioToolAction(StudioSymbol.Down, "加载更多", enabled && !loading) { requestedPages++ }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeskOpenProject(enabled: Boolean, select: () -> Unit, create: () -> Unit) {
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
        contentAlignment = Alignment.TopCenter) {
        ProjectEntryActions(enabled, select, create)
    }
}

internal fun recentDeskBuilds(records: List<StudioTaskRecord>, currentProject: String?): List<StudioTaskRecord> {
    if (currentProject == null) return emptyList()
    return records.filter { record ->
        val run = record.run ?: return@filter false
        val projects = record.projects
        if (projects == null) {
            record.target == currentProject && (run.kind == RunKind.BUILD || run.fact("apk") != null)
        } else {
            val root = projects.primary.takeIf { it.uri == currentProject }
                ?: projects.secondary.singleOrNull { it.uri == currentProject } ?: return@filter false
            run.fact(crossProjectFact(root.id, "apk")) != null
        }
    }.sortedByDescending { it.updatedAtMillis }.take(3)
}

@Composable
internal fun DeskBuild(
    project: ProjectSession, enabled: Boolean, screenshot: BuildScreenshot,
    select: () -> Unit, build: () -> Unit, install: () -> Unit, export: () -> Unit, verify: () -> Unit,
    createProject: () -> Unit, onGradle: (() -> Unit)?,
    builds: List<StudioTaskRecord>, onTask: (String) -> Unit, buildSigned: (() -> Unit)? = null,
) {
    if (project.uri == null) {
        DeskOpenProject(enabled, select, createProject)
        return
    }
    val empty = project.apk == null && builds.isEmpty()
    val alignment = if (empty) Alignment.CenterHorizontally else Alignment.Start
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 2.dp, bottom = 18.dp),
        verticalArrangement = if (empty) Arrangement.Center else Arrangement.Top,
        horizontalAlignment = alignment,
    ) {
        if (empty) {
            StudioIconTile(StudioSymbol.Package, size = 64.dp, accented = true)
            Text(
                project.name.ifBlank { "Android 工程" },
                Modifier.padding(top = 16.dp, bottom = 24.dp).semantics { heading() },
                style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, alignment)) {
            StudioButton(
                onClick = build, enabled = enabled, shape = MaterialTheme.shapes.medium,
                modifier = Modifier.widthIn(min = if (empty) 172.dp else 128.dp).heightIn(min = 48.dp),
            ) {
                ToolButtonLabel(StudioSymbol.Build, "构建 APK")
            }
            buildSigned?.let { StudioToolAction(StudioSymbol.Key, "构建签名 APK", enabled, action = it) }
            onGradle?.let { StudioToolAction(StudioSymbol.History, "Gradle 作业", enabled, action = it) }
        }
        project.apk?.let { apk ->
            HorizontalDivider(Modifier.padding(vertical = 18.dp), color = MaterialTheme.colorScheme.outlineVariant)
            ProjectApkActions(apk, enabled, screenshot, install, export, verify)
        }
        if (builds.isNotEmpty()) {
            HorizontalDivider(Modifier.padding(vertical = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
            Text("最近构建", Modifier.padding(bottom = 6.dp).semantics { heading() },
                style = MaterialTheme.typography.titleMedium)
            builds.forEach { record ->
                val local = record.run?.kind == RunKind.BUILD
                val details = remember(record.phase, record.updatedAtMillis, record.run?.elapsed) {
                    val elapsed = record.run?.elapsed?.takeIf { it > 0L }?.let { millis ->
                        val seconds = millis / 1000
                        when {
                            seconds == 0L -> "用时不足 1 秒"
                            seconds < 60L -> "用时 $seconds 秒"
                            else -> "用时 ${seconds / 60} 分 ${seconds % 60} 秒"
                        }
                    }
                    listOfNotNull(
                        record.phase.title,
                        record.updatedAtMillis.takeIf { it > 0L }?.let(::studioTime),
                        elapsed,
                    ).joinToString(" · ")
                }
                ToolRow(
                    label = if (record.run?.releaseBuild == true) "自有签名构建 · $details" else if (local) details else record.task,
                    symbol = if (local) StudioSymbol.Build else StudioSymbol.Chat,
                    supporting = details.takeUnless { local },
                    onClick = { onTask(record.changeId) },
                )
            }
        }
    }
}
