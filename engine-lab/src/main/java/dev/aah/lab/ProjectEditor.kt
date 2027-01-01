@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.aah.lab

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

@Composable
internal fun ProjectFileRow(
    file: ProjectFile, enabled: Boolean, supporting: String? = null, selected: Boolean? = null, onClick: () -> Unit,
) {
    val name = file.path.substringAfterLast('/')
    val symbol = when {
        file.directory -> StudioSymbol.Folder
        file.path.isStudioArchivePreview() -> StudioSymbol.Package
        file.path.isStudioMediaPreview() -> StudioSymbol.Play
        file.path.hasOfflinePreview -> StudioSymbol.Eye
        name.endsWith(".kt") || name.endsWith(".java") || name.endsWith(".kts") -> StudioSymbol.Code
        else -> StudioSymbol.File
    }
    ToolRow(name, symbol, onClick, supporting, enabled, selected)
}

@Composable
internal fun ProjectEditor(project: CodingWorkspace, draft: ProjectEditorDraft, writable: Boolean = true, onClose: () -> Unit) {
    ProjectEditor(
        draft = draft,
        writable = writable,
        projectKey = project.directory,
        sourcePrefix = "src/main",
        listFiles = { _, _ ->
            ProjectFilePage(project.listFiles().lineSequence().filter(String::isNotEmpty).map { ProjectFile(it, null) }.toList())
        },
        openDocument = { path, _ -> ProjectEditorDocument(ProjectTextPage(project.readFile(path)), editable = true) },
        saveFile = { path, content, original ->
            if (original == null) check(path !in project.listFiles().lineSequence()) { "此文件已存在 $path" }
            else checkEditorBaseline(project.readFile(path), original)
            project.writeFile(path, content)
            null
        },
        onSaved = {},
        onClose = onClose,
    )
}

@Composable
internal fun ProjectEditor(
    project: AndroidProjectTree, queue: StudioQueue, draft: ProjectEditorDraft, writable: Boolean, initialPath: String? = null,
    onSaved: (ProjectFileChange) -> Unit, onClose: () -> Unit,
) {
    if (initialPath != null && initialPath.isStudioArchivePreview()) {
        StudioArchivePreviewDialog(project.uri to initialPath, open = { project.openProjectArchive(initialPath) }, close = onClose)
        return
    }
    if (initialPath != null && initialPath.isStudioMediaPreview()) {
        StudioLocalMediaDialog(project.uri to initialPath, open = { project.openProjectMedia(initialPath) }, close = onClose)
        return
    }
    var archivePath by remember(project.uri) { mutableStateOf<String?>(null) }
    var mediaPath by remember(project.uri) { mutableStateOf<String?>(null) }
    ProjectEditor(
        draft = draft,
        writable = writable,
        projectKey = project.uri,
        initialPath = initialPath,
        sourcePrefix = "app/src/main",
        listFiles = { directory, after -> project.browseRepository(directory, after, includeArchives = true, includeMedia = true) },
        openDocument = project::openEditorFile,
        canCreate = project::canCreateAppFiles,
        saveFile = { path, content, original ->
            queue.withSelectedProjectWrite(project.uri) {
                if (original == null) project.createFile(path, content) else {
                    checkEditorBaseline(project.openEditorFile(path, null).page.content, original)
                    project.writeFile(path, content)
                }
            }
        },
        onSaved = onSaved,
        onClose = onClose,
        openArchive = { archivePath = it },
        openMedia = { mediaPath = it },
        loadPreviewAssets = project::openOfflinePreviewAssets,
    )
    archivePath?.let { path ->
        StudioArchivePreviewDialog(project.uri to path, open = { project.openProjectArchive(path) }) { archivePath = null }
    }
    mediaPath?.let { path ->
        StudioLocalMediaDialog(project.uri to path, open = { project.openProjectMedia(path) }) { mediaPath = null }
    }
}

private fun checkEditorBaseline(current: String, original: String) {
    check(current == original) { "文件已在别处修改。请先复制要保留的改动，再重新打开文件。" }
}

@Composable
private fun ProjectEditor(
    draft: ProjectEditorDraft,
    writable: Boolean,
    projectKey: Any,
    initialPath: String? = null,
    sourcePrefix: String,
    listFiles: (String, String) -> ProjectFilePage,
    openDocument: (String, ProjectTextPosition?) -> ProjectEditorDocument,
    canCreate: () -> Boolean = { true },
    saveFile: (String, String, String?) -> ProjectFileChange?,
    onSaved: (ProjectFileChange) -> Unit,
    onClose: () -> Unit,
    openArchive: ((String) -> Unit)? = null,
    openMedia: ((String) -> Unit)? = null,
    loadPreviewAssets: ((String, String) -> StudioWebAssetLoad)? = null,
) = key(projectKey, draft) {
    val scope = rememberCoroutineScope()
    var directory by remember { mutableStateOf("") }
    val trail = remember { ProjectDirectoryTrail() }
    var pages by remember { mutableIntStateOf(0) }
    var returning by remember { mutableStateOf<ProjectDirectoryPosition?>(null) }
    val listState = key(directory) { rememberLazyListState() }
    var files by remember { mutableStateOf(ProjectFilePage(emptyList())) }
    var loaded by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    // Read-only pages belong to this browser. Only the editable file survives activity recreation.
    var readOnly by remember { mutableStateOf<Pair<String, String>?>(null) }
    val saving = draft.saving
    val opened = draft.opened || readOnly != null
    val editable = draft.opened
    var allowCreate by remember { mutableStateOf(false) }
    val creating = draft.creating
    var showingPreview by remember { mutableStateOf(false) }
    val path = readOnly?.first ?: draft.path
    val code = readOnly?.second ?: draft.code
    val savedCode = readOnly?.second ?: draft.savedCode
    var discardAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun leaving(action: () -> Unit) {
        if (draft.saving) return
        if (draft.dirty) {
            discardAction = action
        } else action()
    }
    var previewStarts by remember { mutableStateOf(listOf(ProjectTextPosition())) }
    var previewNext by remember { mutableStateOf<ProjectTextPosition?>(null) }
    var error by remember { mutableStateOf("") }
    val busy = loading || saving
    val canEdit = writable && editable
    val directFile = !creating && path == initialPath
    val previewKind = OfflinePreviewKind.fromPath(path)
    val canPreview = !creating && previewKind != null && previewStarts.size == 1 && previewNext == null
    val previewActive = showingPreview && canPreview

    suspend fun refreshFiles(target: String = directory, after: String = "", descend: Boolean = false) {
        loading = true
        error = ""
        try {
            val position = if (target != directory) trail.position(target) else null
            val count = position?.pages ?: 1
            val prior = if (after.isEmpty()) ProjectFilePage(emptyList()) else files
            val (page, creationAllowed) = runInterruptible(Dispatchers.IO) {
                readProjectDirectoryPages(target, count, prior, listFiles) to canCreate()
            }
            if (target != directory) {
                if (descend) {
                    val index = listState.firstVisibleItemIndex
                    val row = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? String
                    trail.descend(directory, ProjectDirectoryPosition(pages, index,
                        listState.firstVisibleItemScrollOffset, row))
                }
                trail.arrived(target)
                returning = position
            }
            files = page
            pages = if (after.isEmpty()) count else pages + 1
            directory = target
            allowCreate = creationAllowed
            loaded = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取工程文件"
        } finally {
            loading = false
        }
    }

    suspend fun openFile(file: String, positions: List<ProjectTextPosition>? = null) {
        if (loading || draft.saving) return
        loading = true
        error = ""
        try {
            val document = runInterruptible(Dispatchers.IO) { openDocument(file, positions?.last()) }
            if (draft.dirty || draft.saving) return
            if (document.editable) {
                readOnly = null
                draft.open(file, document.page.content)
            } else {
                draft.clear()
                readOnly = file to document.page.content
            }
            previewStarts = positions ?: listOf(ProjectTextPosition())
            previewNext = document.page.next
            showingPreview = file.hasOfflinePreview && positions == null && document.page.next == null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取 $file"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(initialPath) {
        val file = if (draft.opened && !draft.creating) draft.path else initialPath
        if (projectKey is android.net.Uri && file != null) refreshFiles(file.substringBeforeLast('/', ""))
        else refreshFiles()
        if (!draft.opened && initialPath != null) openFile(initialPath)
    }

    fun createFile(prefix: String) {
        if (loading || draft.saving) return
        readOnly = null
        draft.create(prefix)
        showingPreview = false
        previewStarts = listOf(ProjectTextPosition())
        previewNext = null
        error = ""
    }

    fun returnToFiles() {
        if (directFile) {
            onClose()
            return
        }
        draft.clear()
        readOnly = null
        error = ""
        if (!loaded) scope.launch { refreshFiles() }
    }

    fun openParentDirectory() {
        scope.launch { refreshFiles(directory.substringBeforeLast('/', "")) }
    }

    fun save() {
        if (loading || draft.saving || !draft.opened) return
        if (!writable) {
            error = "任务占用工程，暂时无法保存"
            return
        }
        val save = draft.beginSave()
        error = ""
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var written = false
            try {
                val change = withContext(Dispatchers.IO) {
                    saveFile(save.path, save.content, save.original).also { written = true }
                }
                change?.let(onSaved)
                if (save.original == null) {
                    val parent = if (projectKey is android.net.Uri) save.path.substringBeforeLast('/', "") else ""
                    refreshFiles(parent)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "保存失败"
            } finally {
                // A completed write can outlive its UI coroutine. Keep any newer input dirty.
                draft.finishSave(save, written)
            }
        }
    }

    ToolDialogFrame(
        title = when {
            !opened -> "工程文件"
            creating -> "新建文件"
            previewActive -> "${previewKind?.name.orEmpty()} 预览"
            canEdit -> "编辑文件"
            else -> "只读文件"
        },
        symbol = StudioSymbol.Files,
        busy = busy,
        dismissEnabled = !saving,
        fullScreen = true,
        onDismiss = { if (!saving) leaving(onClose) },
        onRequestDismiss = {
            if (!busy) when {
                opened -> leaving(::returnToFiles)
                directory.isNotEmpty() -> openParentDirectory()
                else -> onClose()
            }
        },
        onBack = when {
            opened -> ({ leaving(::returnToFiles) })
            directory.isNotEmpty() -> ::openParentDirectory
            else -> null
        },
        backEnabled = !busy,
    ) {
        if (error.isNotBlank()) {
            Box(Modifier.fillMaxWidth().heightIn(max = 96.dp).verticalScroll(rememberScrollState()).padding(top = 6.dp)) {
                ToolNotice(error, error = true)
            }
        }
        val editor: @Composable ColumnScope.() -> Unit = {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (creating) {
                    OutlinedTextField(
                        path, { if (draft.creating && !draft.saving) draft.path = it }, Modifier.weight(1f),
                        enabled = canEdit && !busy, singleLine = true, label = { Text("文件路径") },
                        shape = MaterialTheme.shapes.medium,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    )
                } else {
                    SelectionContainer(Modifier.weight(1f)) {
                        Text(path, style = MaterialTheme.typography.titleSmall,
                            maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    }
                }
                if (canPreview) {
                    StudioFilePreviewModes(path, previewActive, { showingPreview = it }, enabled = !busy, compact = true)
                }
                if (canEdit && !previewActive) {
                    val saved = !creating && code == savedCode
                    StudioButton(
                        enabled = !busy && !saved && (!creating || path.isNotBlank() && !path.endsWith('/')),
                        onClick = ::save, shape = MaterialTheme.shapes.medium,
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    ) {
                        Text(when {
                            saving -> "保存中"
                            saved -> "已保存"
                            else -> "保存"
                        })
                    }
                }
            }
            if (!writable && editable) Text("任务占用工程，暂时只读", Modifier.padding(bottom = 6.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!creating && previewKind != null && !canPreview) StudioPreviewPagedNotice(Modifier.padding(bottom = 6.dp))
            if (previewActive && code != savedCode) Text("预览的是未保存的改动", Modifier.padding(bottom = 6.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            key(path, previewStarts.last()) {
                StudioFilePreviewBody(path, code, canPreview, previewActive,
                    Modifier.fillMaxWidth().weight(1f), loadAssets = loadPreviewAssets) {
                    StudioCodeField(path, code, onChange = { if (draft.opened && draft.path == path) draft.code = it },
                        editable = canEdit,
                        enabled = opened && !previewActive && (!loading || saving), firstLine = previewStarts.last().line,
                        modifier = Modifier.fillMaxSize())
                }
            }
            if (!editable && (previewStarts.size > 1 || previewNext != null)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    StudioIconButton(StudioSymbol.Back, "上一页", enabled = !busy && previewStarts.size > 1, onClick = {
                        scope.launch { openFile(path, previewStarts.dropLast(1)) }
                    })
                    Text("第 ${previewStarts.size} 页", style = MaterialTheme.typography.labelLarge)
                    StudioIconButton(StudioSymbol.Chevron, "下一页", enabled = !busy && previewNext != null, onClick = {
                        val next = previewNext ?: return@StudioIconButton
                        scope.launch { openFile(path, previewStarts + next) }
                    })
                }
            }
        }
        LaunchedEffect(directory, returning) {
            returning?.let { position ->
                val header = if (loaded && allowCreate && writable) 1 else 0
                listState.scrollToItem(position.indexIn(files.files, header), position.offset)
                returning = null
            }
        }
        val browser: @Composable ColumnScope.(Boolean) -> Unit = { split ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val color = MaterialTheme.colorScheme.onSurfaceVariant
                if (split && directory.isNotEmpty()) {
                    StudioIconButton(StudioSymbol.Back, "返回上一级", enabled = !busy, onClick = ::openParentDirectory)
                } else StudioMark(StudioSymbol.FolderOpen, Modifier.size(18.dp), color)
                Text(
                    directory.ifEmpty { "根目录" },
                    color = color, style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            key(directory) {
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState, contentPadding = PaddingValues(vertical = 6.dp)) {
                    if (loaded && allowCreate && writable) item {
                        StudioToolRow {
                            StudioToolAction(StudioSymbol.Plus, "新建 Kotlin", !busy) {
                                leaving { createFile("$sourcePrefix/kotlin/") }
                            }
                            StudioToolAction(StudioSymbol.Plus, "新建 Java", !busy) {
                                leaving { createFile("$sourcePrefix/java/") }
                            }
                        }
                    }
                    if (!loaded && !busy) item {
                        StudioToolAction(StudioSymbol.Refresh, "重试") { scope.launch { refreshFiles() } }
                    }
                    if (loaded && !busy && files.files.isEmpty() && files.after == null && error.isEmpty()) {
                        item {
                            Text(
                                if (openArchive != null) "此目录没有可预览的文件" else "此目录没有可读文本文件",
                                Modifier.padding(12.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    items(files.files, key = ProjectFile::path) { file ->
                        val selected = readOnly?.first == file.path || draft.isSelected(file.path)
                        ProjectFileRow(
                            file, enabled = !busy && loaded,
                            supporting = if (directory.isEmpty()) file.path.substringBeforeLast('/', "").ifEmpty { null } else null,
                            selected = if (split) selected else null,
                        ) {
                            if (file.directory) scope.launch { refreshFiles(file.path, descend = true) }
                            else if (openArchive != null && file.path.isStudioArchivePreview()) openArchive(file.path)
                            else if (openMedia != null && file.path.isStudioMediaPreview()) openMedia(file.path)
                            else if (!selected) leaving { scope.launch { openFile(file.path) } }
                        }
                    }
                    files.after?.let { after ->
                        item {
                            TextButton(enabled = !busy, onClick = {
                                scope.launch { refreshFiles(after = after) }
                            }) { Text("加载更多") }
                        }
                    }
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // Keep a usable editor viewport when the landscape keyboard covers most of the window.
            val pane = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).height(maxHeight.coerceAtLeast(260.dp))
            if (opened && maxWidth >= 710.dp) {
                val browserWidth = (maxWidth * .3f).coerceIn(235.dp, 340.dp)
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.width(browserWidth).fillMaxHeight()) { browser(true) }
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Column(Modifier.weight(1f).then(pane), content = editor)
                }
            } else StudioSwitch(opened, "file browser", layered = true, order = { if (it) 1 else 0 }) { showEditor ->
                Column((if (showEditor) pane else Modifier.fillMaxSize()).background(MaterialTheme.colorScheme.surface)) {
                    if (showEditor) editor() else browser(false)
                }
            }
        }
    }
    discardAction?.let { action ->
        AlertDialog(
            onDismissRequest = { discardAction = null },
            title = { Text("放弃未保存的编辑？") },
            text = { Text(path, Modifier.heightIn(max = 148.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { discardAction = null; draft.clear(); action() }) {
                Text("放弃改动", color = MaterialTheme.colorScheme.error)
            } },
            dismissButton = { TextButton(onClick = { discardAction = null }) { Text("继续编辑") } },
        )
    }
}
