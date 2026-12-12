@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.aah.lab

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

@Composable
internal fun ProjectEditor(project: CodingWorkspace, writable: Boolean = true, onClose: () -> Unit) {
    ProjectEditor(
        writable = writable,
        projectKey = project.directory,
        sourcePrefix = "src/main",
        listFiles = { _, _ ->
            ProjectFilePage(project.listFiles().lineSequence().filter(String::isNotEmpty).map { ProjectFile(it, null) }.toList())
        },
        openDocument = { path, _ -> ProjectEditorDocument(ProjectTextPage(project.readFile(path)), editable = true) },
        saveFile = { path, content, creating ->
            check(!creating || path !in project.listFiles().lineSequence()) { "此文件已存在 $path" }
            project.writeFile(path, content)
            null
        },
        onSaved = {},
        onClose = onClose,
    )
}

@Composable
internal fun ProjectEditor(project: AndroidProjectTree, writable: Boolean = true, initialPath: String? = null, onSaved: (ProjectFileChange) -> Unit, onClose: () -> Unit) {
    ProjectEditor(
        writable = writable,
        projectKey = project.uri,
        initialPath = initialPath,
        sourcePrefix = "app/src/main",
        listFiles = project::browseRepository,
        openDocument = project::openEditorFile,
        canCreate = project::canCreateAppFiles,
        saveFile = { path, content, creating ->
            if (creating) project.createFile(path, content) else project.writeFile(path, content)
        },
        onSaved = onSaved,
        onClose = onClose,
    )
}

@Composable
private fun ProjectEditor(
    writable: Boolean,
    projectKey: Any,
    initialPath: String? = null,
    sourcePrefix: String,
    listFiles: (String, String) -> ProjectFilePage,
    openDocument: (String, ProjectTextPosition?) -> ProjectEditorDocument,
    canCreate: () -> Boolean = { true },
    saveFile: (String, String, Boolean) -> ProjectFileChange?,
    onSaved: (ProjectFileChange) -> Unit,
    onClose: () -> Unit,
) = key(projectKey) {
    val scope = rememberCoroutineScope()
    var directory by remember { mutableStateOf("") }
    var files by remember { mutableStateOf(ProjectFilePage(emptyList())) }
    var loaded by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf(false) }
    var editable by remember { mutableStateOf(false) }
    var allowCreate by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var showingSvg by remember { mutableStateOf(false) }
    var path by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var savedCode by remember { mutableStateOf("") }
    var discardAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun leaving(action: () -> Unit) {
        if (opened && editable && code != savedCode) discardAction = action else action()
    }
    var previewStarts by remember { mutableStateOf(listOf(ProjectTextPosition())) }
    var previewNext by remember { mutableStateOf<ProjectTextPosition?>(null) }
    var error by remember { mutableStateOf("") }
    val busy = loading || saving
    val canPreviewSvg = !creating && path.endsWith(".svg", ignoreCase = true) &&
        previewStarts.size == 1 && previewNext == null

    suspend fun refreshFiles(target: String = directory, after: String = "") {
        loading = true
        error = ""
        try {
            val (page, creationAllowed) = runInterruptible(Dispatchers.IO) { listFiles(target, after) to canCreate() }
            files = if (after.isEmpty()) page else page.copy(files = (files.files + page.files).distinctBy(ProjectFile::path))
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
        loading = true
        error = ""
        try {
            val document = runInterruptible(Dispatchers.IO) { openDocument(file, positions?.last()) }
            code = document.page.content
            savedCode = code
            editable = document.editable
            previewStarts = positions ?: listOf(ProjectTextPosition())
            previewNext = document.page.next
            path = file
            creating = false
            showingSvg = file.endsWith(".svg", ignoreCase = true) && positions == null && document.page.next == null
            opened = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取 $file"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(initialPath) {
        if (initialPath != null) {
            if (projectKey is android.net.Uri) refreshFiles(initialPath.substringBeforeLast('/', ""))
            else refreshFiles()
            openFile(initialPath)
        } else refreshFiles()
    }

    fun createFile(prefix: String) {
        path = prefix
        code = ""
        savedCode = ""
        showingSvg = false
        previewStarts = listOf(ProjectTextPosition())
        previewNext = null
        error = ""
        creating = true
        editable = true
        opened = true
    }


    fun returnToFiles() {
        opened = false
        error = ""
        if (!loaded) scope.launch { refreshFiles() }
    }

    fun openParentDirectory() {
        scope.launch { refreshFiles(directory.substringBeforeLast('/', "")) }
    }

    fun save() {
        if (!writable) {
            error = "当前工程任务正在执行，暂停后可保存"
            return
        }
        val targetPath = path
        val content = code
        val create = creating
        saving = true
        error = ""
        scope.launch {
            try {
                val change = withContext(Dispatchers.IO) {
                    if (!create) check(openDocument(targetPath, null).page.content == savedCode) { "文件已被修改，请重新打开后合并" }
                    saveFile(targetPath, content, create)
                }
                change?.let(onSaved)
                opened = false
                refreshFiles()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "保存失败"
            } finally {
                saving = false
            }
        }
    }

    ToolDialogFrame(
        title = when {
            !opened -> "工程文件"
            creating -> "新建文件"
            showingSvg && canPreviewSvg -> "SVG 预览"
            editable -> "编辑文件"
            else -> "查看文件"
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
        Spacer(Modifier.height(8.dp))
        val editor: @Composable ColumnScope.() -> Unit = {
            if (creating) {
                OutlinedTextField(
                    path, { path = it }, Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    enabled = !busy, singleLine = true, label = { Text("文件路径") },
                    shape = MaterialTheme.shapes.medium,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
            } else {
                val name = path.substringAfterLast('/')
                ToolRow(
                    label = name,
                    symbol = StudioSymbol.File,
                    onClick = null,
                    supporting = path.substringBeforeLast('/', "").ifEmpty { null },
                )
            }
            key(path, previewStarts.last()) {
                StudioSwitch(showingSvg && canPreviewSvg, "preview and code", Modifier.fillMaxWidth().weight(1f),
                    order = { if (it) 0 else 1 }) { preview ->
                    if (preview) StudioSvgPreview(code, Modifier.fillMaxSize())
                    else StudioCodeField(path, code, onChange = { code = it }, editable = editable,
                        enabled = !busy && opened && !showingSvg, firstLine = previewStarts.last().line,
                        modifier = Modifier.fillMaxSize())
                }
            }
            if (error.isNotEmpty()) Box(Modifier.padding(top = 8.dp)) { ToolNotice(error, error = true) }
            FlowRow(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (canPreviewSvg) {
                    TextButton(enabled = !busy, onClick = { showingSvg = !showingSvg }) {
                        Text(if (showingSvg) "查看源码" else "预览 SVG")
                    }
                }
                if (editable && !showingSvg) {
                    Button(enabled = !busy, onClick = ::save, shape = MaterialTheme.shapes.medium) {
                        ToolButtonLabel(StudioSymbol.Check, "保存")
                    }
                    TextButton(enabled = !busy, onClick = { leaving(::returnToFiles) }) { Text("取消编辑") }
                }
                if (!editable && (previewStarts.size > 1 || previewNext != null)) {
                    OutlinedButton(enabled = !busy && previewStarts.size > 1, onClick = {
                        scope.launch { openFile(path, previewStarts.dropLast(1)) }
                    }) { ToolButtonLabel(StudioSymbol.Back, "上一页") }
                    OutlinedButton(enabled = !busy && previewNext != null, onClick = {
                        val next = previewNext ?: return@OutlinedButton
                        scope.launch { openFile(path, previewStarts + next) }
                    }) { ToolButtonLabel(StudioSymbol.Chevron, "下一页") }
                }
            }
        }
        val listState = key(directory) { rememberLazyListState() }
        val browser: @Composable ColumnScope.(Boolean) -> Unit = { split ->
            Row(
                Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp).heightIn(min = 32.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val color = MaterialTheme.colorScheme.onSurfaceVariant
                if (split && directory.isNotEmpty()) {
                    StudioIconButton(StudioSymbol.Back, "返回上一级", enabled = !busy, onClick = ::openParentDirectory)
                } else StudioMark(StudioSymbol.FolderOpen, Modifier.size(18.dp), color)
                Text(
                    directory.ifEmpty { "根目录" },
                    color = color, style = MaterialTheme.typography.labelMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            key(directory) {
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState, contentPadding = PaddingValues(vertical = 6.dp)) {
                    if (loaded && !busy && files.files.isEmpty() && files.after == null && error.isEmpty()) {
                        item {
                            Text(
                                "此目录没有可读文本文件", Modifier.padding(12.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    items(files.files, key = ProjectFile::path) { file ->
                        ToolRow(
                            label = file.path.substringAfterLast('/'),
                            symbol = if (file.directory) StudioSymbol.Folder else StudioSymbol.File,
                            onClick = {
                                if (file.directory) scope.launch { refreshFiles(file.path) }
                                else if (!opened || path != file.path) leaving { scope.launch { openFile(file.path) } }
                            },
                            supporting = if (directory.isEmpty()) file.path.substringBeforeLast('/', "").ifEmpty { null } else null,
                            enabled = !busy && loaded,
                            selected = if (split) opened && path == file.path else null,
                        )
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
            if (!opened && error.isNotEmpty()) ToolNotice(error, error = true)
            if (loaded && allowCreate || !loaded && !busy) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                FlowRow(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (loaded && allowCreate) {
                        OutlinedButton(enabled = !busy, onClick = { leaving { createFile("$sourcePrefix/kotlin/") } }) {
                            ToolButtonLabel(StudioSymbol.Plus, if (split) "Kotlin" else "新建 Kotlin 文件")
                        }
                        OutlinedButton(enabled = !busy, onClick = { leaving { createFile("$sourcePrefix/java/") } }) {
                            ToolButtonLabel(StudioSymbol.Plus, if (split) "Java" else "新建 Java 文件")
                        }
                    } else {
                        OutlinedButton(onClick = { scope.launch { refreshFiles() } }) {
                            ToolButtonLabel(StudioSymbol.Refresh, "重试")
                        }
                    }
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (opened && maxWidth >= 710.dp) {
                val browserWidth = (maxWidth * .3f).coerceIn(235.dp, 340.dp)
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.width(browserWidth).fillMaxHeight()) { browser(true) }
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Column(Modifier.weight(1f).fillMaxHeight(), content = editor)
                }
            } else StudioSwitch(opened, "file browser", layered = true, order = { if (it) 1 else 0 }) { showEditor ->
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                    if (showEditor) editor() else browser(false)
                }
            }
        }
    }
    discardAction?.let { action ->
        AlertDialog(
            onDismissRequest = { discardAction = null },
            title = { Text("放弃未保存的编辑？") },
            confirmButton = { TextButton(onClick = { discardAction = null; action() }) { Text("放弃") } },
            dismissButton = { TextButton(onClick = { discardAction = null }) { Text("继续编辑") } },
        )
    }
}
