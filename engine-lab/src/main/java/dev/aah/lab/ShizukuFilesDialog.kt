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

    val canNavigate = !busy && editing != FileEdit.REPLACE
    val canList = canNavigate && packageName.isNotBlank()
    val canRead = canList && fileName.isNotEmpty()
    val rootDirectory = directory.substringBefore('/')
    val textError = remember(text) {
        try {
            ShizukuFileScope.encodeText(text)
            null
        } catch (error: IllegalArgumentException) {
            error.message ?: "文件内容无效"
        }
    }
    ToolDialogFrame(
        title = "Android/data",
        symbol = StudioSymbol.Device,
        busy = busy,
        dismissEnabled = !busy,
        onDismiss = { if (!busy) close() },
    ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (status) {
                ShizukuFilesStatus.READY -> {
                    OutlinedTextField(
                        packageName, {
                            if (it.length <= 255 && it.none(Char::isISOControl)) {
                                packageName = it
                                changeDirectory(rootDirectory)
                            }
                        }, Modifier.fillMaxWidth(), enabled = canNavigate, singleLine = true,
                        label = { Text("应用包名") },
                        leadingIcon = { StudioMark(StudioSymbol.Package, Modifier.size(20.dp)) },
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (root in listOf("files", "cache")) {
                            FilterChip(
                                selected = rootDirectory == root,
                                onClick = { if (directory != root) changeDirectory(root) },
                                label = { Text("$root/") },
                                leadingIcon = { StudioMark(StudioSymbol.Folder, Modifier.size(16.dp)) },
                                enabled = canNavigate,
                            )
                        }
                    }
                    OutlinedTextField(
                        directory.substringAfter('/', ""), { suffix ->
                            if (suffix.length <= 4096 && suffix.none { it == '\\' || it.isISOControl() }) {
                                changeDirectory(if (suffix.isEmpty()) rootDirectory else "$rootDirectory/$suffix")
                            }
                        }, Modifier.fillMaxWidth(), enabled = canNavigate, singleLine = true,
                        prefix = { Text("$rootDirectory/") }, label = { Text("子目录（可选）") },
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(enabled = canList, onClick = { list(directory) }) {
                            ToolButtonLabel(StudioSymbol.FolderOpen, "列出目录")
                        }
                        if ('/' in directory.trimEnd('/')) {
                            TextButton(enabled = canList, onClick = { list(directory.trimEnd('/').substringBeforeLast('/')) }) {
                                ToolButtonLabel(StudioSymbol.Back, "上一级")
                            }
                        }
                    }
                    entries?.let { children ->
                        if (children.isEmpty()) {
                            Text(
                                "目录为空", Modifier.padding(horizontal = 12.dp),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else key(directory) {
                            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 192.dp)) {
                                    items(children, key = { it }) { child ->
                                        val isDirectory = child.endsWith('/')
                                        ToolRow(
                                            label = child,
                                            symbol = if (isDirectory) StudioSymbol.Folder else StudioSymbol.File,
                                            enabled = canNavigate,
                                            selected = if (isDirectory) null else fileName == child,
                                            onClick = {
                                                if (isDirectory) list("$directory/${child.dropLast(1)}")
                                                else {
                                                    fileName = child
                                                    clearPreview()
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    OutlinedTextField(
                        fileName, {
                            if (it.length <= 255 && it.none { char -> char == '/' || char == '\\' || char.isISOControl() }) {
                                fileName = it
                                clearPreview()
                            }
                        }, Modifier.fillMaxWidth(), enabled = canNavigate, singleLine = true,
                        label = { Text("文件名") },
                        leadingIcon = { StudioMark(StudioSymbol.File, Modifier.size(20.dp)) },
                    )
                    if (editing == null) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(enabled = canRead, onClick = { openText(create = false) }) {
                            ToolButtonLabel(StudioSymbol.File, "读取文本")
                        }
                        OutlinedButton(enabled = canRead, onClick = ::verifyDigest) { Text("校验 SHA-256") }
                        TextButton(enabled = !busy, onClick = { editing = FileEdit.CREATE }) {
                            ToolButtonLabel(StudioSymbol.Plus, "新建文本")
                        }
                    }
                    editing?.let { edit ->
                        OutlinedTextField(
                            text, { text = it }, Modifier.fillMaxWidth(), enabled = !busy,
                            label = { Text("文件内容") }, supportingText = { Text(textError ?: "UTF-8，最多 32 KiB") },
                            isError = textError != null, minLines = 3, maxLines = 8,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (edit == FileEdit.CREATE) {
                                Button(enabled = canRead && textError == null, onClick = { openText(create = true) }) {
                                    ToolButtonLabel(StudioSymbol.Plus, "新建并回读")
                                }
                            } else {
                                Button(
                                    enabled = !busy && textError == null && preview?.let { it.text != text } == true,
                                    onClick = { preview?.let { confirmation = TextReplacement(it, text) } },
                                ) { ToolButtonLabel(StudioSymbol.Check, "写回文件") }
                            }
                            TextButton(enabled = !busy, onClick = {
                                editing = null
                                text = ""
                            }) { Text("取消编辑") }
                        }
                    }
                }
                else -> {
                    ToolNotice(when (status) {
                        ShizukuFilesStatus.OFFLINE -> "Shizuku 未运行。请在 Shizuku 应用启动服务。"
                        ShizukuFilesStatus.UNSUPPORTED -> "请更新到支持用户服务的 Shizuku 版本。"
                        ShizukuFilesStatus.ROOT_UNSUPPORTED -> "请使用 ADB 或无线调试启动 Shizuku。"
                        ShizukuFilesStatus.PERMISSION_REQUIRED -> "AAH 尚未获得 Shizuku 授权。"
                        ShizukuFilesStatus.PERMISSION_DENIED -> "Shizuku 授权被拒绝。请在 Shizuku 的已授权应用中为 AAH 开启权限。"
                        ShizukuFilesStatus.READY -> ""
                    })
                    if (status == ShizukuFilesStatus.PERMISSION_REQUIRED || status == ShizukuFilesStatus.PERMISSION_DENIED) {
                        Button(onClick = {
                            error = ""
                            try {
                                client.requestPermission()
                            } catch (failure: Exception) {
                                error = failure.message ?: "无法请求 Shizuku 授权"
                            }
                        }) { ToolButtonLabel(StudioSymbol.Key, "授权 Shizuku") }
                    } else {
                        OutlinedButton(onClick = client::refresh) { ToolButtonLabel(StudioSymbol.Refresh, "刷新状态") }
                    }
                }
            }
            if (error.isNotBlank()) ToolNotice(error, error = true)
            if (status == ShizukuFilesStatus.READY && editing == null) {
                digest?.let { value ->
                    Text("SHA-256", style = MaterialTheme.typography.labelLarge)
                    ToolCodeBlock(value)
                }
                preview?.let { result ->
                    Text(verification.label, style = MaterialTheme.typography.labelLarge)
                    ToolCodeBlock(
                        result.text.ifEmpty { "空文件" },
                        Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState()),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (verification != VerifiedText.CREATED) {
                            OutlinedButton(enabled = !busy, onClick = {
                                editing = FileEdit.REPLACE
                                text = result.text
                            }) { ToolButtonLabel(StudioSymbol.Edit, "编辑文本") }
                        }
                        TextButton(enabled = !busy, onClick = { onUseDocument(result) }) { Text("用于本地文件任务") }
                    }
                }
            }
        }
    }
    confirmation?.let { replacement ->
        AlertDialog(
            onDismissRequest = { confirmation = null },
            icon = { StudioMark(StudioSymbol.Warning, tint = MaterialTheme.colorScheme.error) },
            title = { Text("写回所选文件？") },
            text = { Text(replacement.original.path) },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("返回编辑") } },
            confirmButton = {
                Button(enabled = status == ShizukuFilesStatus.READY, onClick = { replace(replacement) }) {
                    ToolButtonLabel(StudioSymbol.Check, "写回并校验")
                }
            },
        )
    }
}
