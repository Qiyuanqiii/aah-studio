@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class ShizukuTextSelection(val packageName: String, val relativePath: String, val text: String) {
    val path: String get() = "/Android/data/$packageName/$relativePath"
}

private enum class FileEdit { CREATE, REPLACE }

private val shizukuRoots = listOf("files", "cache")

private enum class VerifiedText(val label: String) {
    READ("已读取"),
    CREATED("已新建并回读"),
    REPLACED("已写回并回读"),
}

private data class TextReplacement(val original: ShizukuTextSelection, val draft: String)

@Composable
internal fun ShizukuFilesDialog(
    lifecycle: Lifecycle,
    onUseDocument: (ShizukuTextSelection) -> Unit,
    close: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val client = remember(context) { ShizukuFilesClient(context) }
    val status by client.status.collectAsState()
    DisposableEffect(client, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) client.refresh()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            client.close()
        }
    }

    var packageName by rememberSaveable { mutableStateOf(context.packageName) }
    var directory by rememberSaveable { mutableStateOf("files") }
    var fileName by rememberSaveable { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<String>?>(null) }
    var preview by remember { mutableStateOf<ShizukuTextSelection?>(null) }
    var digest by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<FileEdit?>(null) }
    var confirmation by remember { mutableStateOf<TextReplacement?>(null) }
    var text by remember { mutableStateOf("") }
    var verification by remember { mutableStateOf(VerifiedText.READ) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    val scope = rememberCoroutineScope()

    fun clearPreview() {
        preview = null
        digest = null
        error = ""
    }

    fun changeDirectory(path: String) {
        directory = path
        fileName = ""
        entries = null
        clearPreview()
    }

    fun runOperation(operation: suspend () -> Unit) {
        if (busy || status != ShizukuFilesStatus.READY) return
        busy = true
        error = ""
        scope.launch {
            try {
                operation()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = failure.message ?: "无法访问 Android/data"
            } finally {
                busy = false
            }
        }
    }

    fun list(path: String) {
        val targetPackage = packageName.trim()
        val targetDirectory = path.trimEnd('/')
        runOperation {
            clearPreview()
            val children = client.list(targetPackage, targetDirectory)
            if (directory != targetDirectory) changeDirectory(targetDirectory)
            entries = children
        }
    }

    fun openText(create: Boolean) {
        val targetPackage = packageName.trim()
        val path = "${directory.trimEnd('/')}/$fileName"
        val draft = text
        runOperation {
            clearPreview()
            val content = if (create) client.create(targetPackage, path, draft) else client.read(targetPackage, path)
            if (create) {
                editing = null
                text = ""
                entries = null
            }
            preview = ShizukuTextSelection(targetPackage, path, content)
            verification = if (create) VerifiedText.CREATED else VerifiedText.READ
        }
    }

    fun verifyDigest() {
        val targetPackage = packageName.trim()
        val path = "${directory.trimEnd('/')}/$fileName"
        runOperation {
            clearPreview()
            digest = client.sha256(targetPackage, path)
        }
    }

    fun replace(replacement: TextReplacement) {
        val (original, draft) = replacement
        confirmation = null
        runOperation {
            clearPreview()
            val verified = try {
                client.replace(original.packageName, original.relativePath, original.text, draft)
            } catch (_: ShizukuFileChangedException) {
                error = "文件已变化。请取消编辑并重新读取原文件。"
                return@runOperation
            }
            editing = null
            text = ""
            preview = original.copy(text = verified)
            verification = VerifiedText.REPLACED
        }
    }

    val rootDirectory = directory.substringBefore('/')
    val canList = !busy && packageName.isNotBlank()
    val canRead = canList && fileName.isNotEmpty()
    val result = preview
    val hash = digest
    val edit = editing
    val ready = status == ShizukuFilesStatus.READY
    val subpage = edit != null || result != null || hash != null
    val path = "/Android/data/${packageName.trim()}/${directory.trimEnd('/')}/"
    fun leave(action: () -> Unit) {
        if (busy) return
        if (edit != null && text != (if (edit == FileEdit.REPLACE) result?.text else "")) {
            discard = action
        } else action()
    }
    fun back() {
        leave {
            if (edit != null) {
                editing = null
                text = ""
                error = ""
            } else if (subpage) clearPreview() else close()
        }
    }

    val fileField: @Composable () -> Unit = {
        OutlinedTextField(
            fileName, {
                if (it.length <= 255 && it.none { char -> char == '/' || char == '\\' || char.isISOControl() }) {
                    fileName = it
                    clearPreview()
                }
            }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
            label = { Text("文件名") }, shape = MaterialTheme.shapes.medium,
            leadingIcon = { StudioMark(StudioSymbol.File, Modifier.size(20.dp)) },
        )
    }
    ToolDialogFrame(
        title = when {
            !ready -> "Shizuku 文件"
            edit == FileEdit.CREATE -> "新建文本"
            edit == FileEdit.REPLACE -> "编辑文本"
            hash != null -> "SHA-256"
            result != null -> "文本预览"
            else -> "Android/data"
        },
        symbol = StudioSymbol.Device,
        busy = busy, dismissEnabled = !busy, backEnabled = !busy,
        onDismiss = { leave(close) },
        onBack = if (subpage) ::back else null,
        onRequestDismiss = ::back,
    ) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(busy) { if (busy) focus.clearFocus() }
        val rootScroll = rememberScrollState()
        val scroll = if (!subpage) rootScroll else key(edit, hash != null) { rememberScrollState() }
        LaunchedEffect(error) { if (error.isNotBlank()) scroll.scrollTo(0) }
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (error.isNotBlank()) ToolNotice(error, error = true)
            when {
                !ready -> {
                    ToolNotice(when (status) {
                        ShizukuFilesStatus.OFFLINE -> "请在 Shizuku 中启动服务。"
                        ShizukuFilesStatus.UNSUPPORTED -> "请更新到支持用户服务的 Shizuku 版本。"
                        ShizukuFilesStatus.ROOT_UNSUPPORTED -> "请使用 ADB 或无线调试启动 Shizuku。"
                        ShizukuFilesStatus.PERMISSION_REQUIRED -> "AAH 需要 Shizuku 授权才能访问 Android/data 中的 files 和 cache。"
                        ShizukuFilesStatus.PERMISSION_DENIED -> "授权被拒绝。请在 Shizuku 的已授权应用中为 AAH 开启权限。"
                        ShizukuFilesStatus.READY -> ""
                    })
                    if (status == ShizukuFilesStatus.PERMISSION_REQUIRED || status == ShizukuFilesStatus.PERMISSION_DENIED) {
                        StudioButton(enabled = !busy, onClick = {
                            error = ""
                            try {
                                client.requestPermission()
                            } catch (failure: Exception) {
                                error = failure.message ?: "无法请求 Shizuku 授权"
                            }
                        }) { ToolButtonLabel(StudioSymbol.Key, "授权 Shizuku") }
                    } else {
                        OutlinedButton(enabled = !busy, onClick = client::refresh) {
                            ToolButtonLabel(StudioSymbol.Refresh, "刷新状态")
                        }
                    }
                }
                edit != null -> {
                    val textError = remember(text) {
                        try {
                            ShizukuFileScope.encodeText(text)
                            null
                        } catch (failure: IllegalArgumentException) {
                            failure.message ?: "文件内容无效"
                        }
                    }
                    Text(if (edit == FileEdit.CREATE) path else path + fileName, style = MaterialTheme.typography.bodySmall)
                    if (edit == FileEdit.CREATE) fileField()
                    OutlinedTextField(
                        text, { text = it }, Modifier.fillMaxWidth(), enabled = !busy,
                        label = { Text("文件内容") }, supportingText = { Text(textError ?: "UTF-8，最多 32 KiB") },
                        isError = textError != null, minLines = 5, maxLines = 12, shape = MaterialTheme.shapes.medium,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (edit == FileEdit.CREATE) {
                            StudioButton(enabled = canRead && textError == null, onClick = { openText(create = true) }) {
                                ToolButtonLabel(StudioSymbol.Plus, "新建并回读")
                            }
                        } else {
                            StudioButton(
                                enabled = !busy && textError == null && result != null && result.text != text,
                                onClick = { if (result != null) confirmation = TextReplacement(result, text) },
                            ) { ToolButtonLabel(StudioSymbol.Check, "写回文件") }
                        }
                        TextButton(enabled = !busy, onClick = ::back) { Text("取消编辑") }
                    }
                }
                result != null -> {
                    Text(result.path, style = MaterialTheme.typography.bodySmall)
                    if (verification != VerifiedText.READ) Text(verification.label,
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StudioButton(enabled = !busy, onClick = { onUseDocument(result) }) {
                            ToolButtonLabel(StudioSymbol.Plus, "添加到会话")
                        }
                        // A creation receipt cannot be used for replacement. Read the new file explicitly first.
                        if (verification != VerifiedText.CREATED) {
                            OutlinedButton(enabled = !busy, onClick = {
                                editing = FileEdit.REPLACE
                                text = result.text
                            }) { ToolButtonLabel(StudioSymbol.Edit, "编辑文本") }
                        } else {
                            StudioToolAction(StudioSymbol.Refresh, "重新读取", !busy) { openText(create = false) }
                        }
                    }
                    if (result.text.isEmpty()) Text("空文件", style = MaterialTheme.typography.bodyMedium)
                    else ToolCodeBlock(result.text)
                }
                hash != null -> {
                    Text(path + fileName, style = MaterialTheme.typography.bodySmall)
                    ToolCodeBlock(hash)
                }
                else -> {
                    OutlinedTextField(
                        packageName, {
                            if (it.length <= 255 && it.none(Char::isISOControl)) {
                                packageName = it
                                changeDirectory(rootDirectory)
                            }
                        }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                        label = { Text("应用包名") }, shape = MaterialTheme.shapes.medium,
                        leadingIcon = { StudioMark(StudioSymbol.Package, Modifier.size(20.dp)) },
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StudioChoices(shizukuRoots.map { "$it/" }, shizukuRoots.indexOf(rootDirectory),
                            enabled = !busy, role = Role.RadioButton) { index ->
                            // Re-selecting the current root from a subdirectory goes back to that root.
                            val root = shizukuRoots[index]
                            if (directory != root) changeDirectory(root)
                            keyboard?.hide()
                        }
                        if ('/' in directory.trimEnd('/')) {
                            StudioToolAction(StudioSymbol.Back, "上一级", canList) {
                                list(directory.trimEnd('/').substringBeforeLast('/'))
                            }
                        }
                        // Screen readers may not offer a click action on an already selected radio.
                        if (directory != rootDirectory) {
                            StudioToolAction(StudioSymbol.Folder, "回到根目录", enabled = !busy) {
                                changeDirectory(rootDirectory)
                                keyboard?.hide()
                            }
                        }
                    }
                    OutlinedTextField(
                        directory.substringAfter('/', ""), { suffix ->
                            if (suffix.length <= 4096 && suffix.none { it == '\\' || it.isISOControl() }) {
                                changeDirectory(if (suffix.isEmpty()) rootDirectory else "$rootDirectory/$suffix")
                            }
                        }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                        prefix = { Text("$rootDirectory/") }, label = { Text("子目录（可选）") },
                        shape = MaterialTheme.shapes.medium,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(enabled = canList, onClick = { list(directory) }) {
                            ToolButtonLabel(StudioSymbol.FolderOpen, "列出目录")
                        }
                        StudioToolAction(StudioSymbol.Plus, "新建文本", canList) {
                            focus.clearFocus()
                            error = ""
                            editing = FileEdit.CREATE
                        }
                    }
                    entries?.let { children ->
                        if (children.isEmpty()) {
                            Text("目录为空", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else key(directory) {
                            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 224.dp)) {
                                items(children, key = { it }) { child ->
                                    val folder = child.endsWith('/')
                                    ToolRow(child, if (folder) StudioSymbol.Folder else StudioSymbol.File,
                                        enabled = !busy, selected = if (folder) null else fileName == child,
                                        onClick = {
                                            if (folder) list("$directory/${child.dropLast(1)}")
                                            else {
                                                fileName = child
                                                clearPreview()
                                            }
                                        })
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    fileField()
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StudioButton(enabled = canRead, onClick = { openText(create = false) }) {
                            ToolButtonLabel(StudioSymbol.File, "读取文本")
                        }
                        OutlinedButton(enabled = canRead, onClick = ::verifyDigest) { Text("校验 SHA-256") }
                    }
                }
            }
        }
    }
    confirmation?.let { replacement ->
        StudioAlertDialog(
            onDismissRequest = { confirmation = null },
            icon = { StudioMark(StudioSymbol.Warning, tint = MaterialTheme.colorScheme.error) },
            title = { Text("覆盖原文件？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("写回会替换原内容，并回读校验。")
                    Text(replacement.original.path)
                }
            },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("返回编辑") } },
            confirmButton = {
                val visual = LocalStudioVisuals.current
                // This native confirmation inherits Material's default label color.
                val danger = if (visual.mode == StudioThemeMode.NATIVE) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else ButtonDefaults.buttonColors(containerColor = visual.dangerAction, contentColor = visual.onDangerAction)
                Button(enabled = ready && !busy, onClick = { replace(replacement) }, colors = danger) {
                    ToolButtonLabel(StudioSymbol.Check, "写回并校验")
                }
            },
        )
    }
    discard?.let { action ->
        StudioAlertDialog(
            onDismissRequest = { discard = null },
            title = { Text("放弃未保存的编辑？") },
            text = { Text(path + fileName, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(onClick = { discard = null; action() }) { Text("放弃改动", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { discard = null }) { Text("继续编辑") } },
        )
    }
}
