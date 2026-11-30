@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
internal fun ProjectEditor(project: CodingWorkspace, onClose: () -> Unit) {
    ProjectEditor(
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
internal fun ProjectEditor(project: AndroidProjectTree, initialPath: String? = null, onSaved: (ProjectFileChange) -> Unit, onClose: () -> Unit) {
    ProjectEditor(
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
    var path by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var previewStarts by remember { mutableStateOf(listOf(ProjectTextPosition())) }
    var previewNext by remember { mutableStateOf<ProjectTextPosition?>(null) }
    var error by remember { mutableStateOf("") }
    val busy = loading || saving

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
            editable = document.editable
            previewStarts = positions ?: listOf(ProjectTextPosition())
            previewNext = document.page.next
            path = file
            creating = false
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
        if (initialPath != null) openFile(initialPath) else refreshFiles()
    }

    fun createFile(prefix: String) {
        path = prefix
        code = ""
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
        val targetPath = path
        val content = code
        val create = creating
        saving = true
        error = ""
        scope.launch {
            try {
                val change = withContext(Dispatchers.IO) { saveFile(targetPath, content, create) }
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
            editable -> "编辑文件"
            else -> "查看文件"
        },
        symbol = StudioSymbol.Files,
        busy = busy,
        dismissEnabled = !saving,
        onDismiss = { if (!saving) onClose() },
        onBack = when {
            opened -> ::returnToFiles
            directory.isNotEmpty() -> ::openParentDirectory
            else -> null
        },
        backEnabled = !busy,
    ) {
        Spacer(Modifier.height(12.dp))
        if (opened) {
            if (creating) {
                OutlinedTextField(
                    path, { path = it }, Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    enabled = !busy, singleLine = true, label = { Text("文件路径") },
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
            key(if (editable) null else previewStarts.last()) {
                OutlinedTextField(
                    code, { code = it }, Modifier.fillMaxWidth().weight(1f),
                    enabled = !busy,
                    readOnly = !editable,
                    label = { Text("文件内容") },
                    shape = MaterialTheme.shapes.medium,
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                    ),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
            }
            if (error.isNotEmpty()) Box(Modifier.padding(top = 8.dp)) { ToolNotice(error, error = true) }
            FlowRow(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (editable) {
                    Button(enabled = !busy, onClick = ::save) { ToolButtonLabel(StudioSymbol.Check, "保存") }
                    TextButton(enabled = !busy, onClick = ::returnToFiles) { Text("取消编辑") }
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
        } else {
            Row(
                Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp).heightIn(min = 32.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val color = MaterialTheme.colorScheme.onSurfaceVariant
                StudioMark(StudioSymbol.FolderOpen, Modifier.size(18.dp), color)
                Text(
                    directory.ifEmpty { "根目录" },
                    color = color, style = MaterialTheme.typography.labelMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            key(directory) {
                LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(vertical = 6.dp)) {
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
                                scope.launch {
                                    if (file.directory) refreshFiles(file.path) else openFile(file.path)
                                }
                            },
                            supporting = if (directory.isEmpty()) file.path.substringBeforeLast('/', "").ifEmpty { null } else null,
                            enabled = !busy && loaded,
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
            if (error.isNotEmpty()) ToolNotice(error, error = true)
            if (loaded && allowCreate || !loaded && !busy) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                FlowRow(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (loaded && allowCreate) {
                        OutlinedButton(enabled = !busy, onClick = { createFile("$sourcePrefix/kotlin/") }) {
                            ToolButtonLabel(StudioSymbol.Plus, "新建 Kotlin 文件")
                        }
                        OutlinedButton(enabled = !busy, onClick = { createFile("$sourcePrefix/java/") }) {
                            ToolButtonLabel(StudioSymbol.Plus, "新建 Java 文件")
                        }
                    } else {
                        OutlinedButton(onClick = { scope.launch { refreshFiles() } }) {
                            ToolButtonLabel(StudioSymbol.Refresh, "重试")
                        }
                    }
                }
            }
        }
    }
}
