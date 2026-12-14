package dev.aah.lab

import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal fun String.isSvg() = endsWith(".svg", ignoreCase = true)

internal data class StudioFiles(
    val changed: List<String> = emptyList(),
    val delivered: List<String> = emptyList(),
    val otherSvg: List<String> = emptyList(),
    val error: String? = null,
) {
    val taskFiles = (changed + delivered).distinct().sortedByDescending { it.isSvg() }
    val paths = taskFiles + otherSvg
    val featured = taskFiles.firstOrNull { it.isSvg() }
}

internal val StudioTaskRecord.deliveryChangeId: String?
    get() = (delivery?.get("change_id") as? JsonPrimitive)?.contentOrNull

internal fun studioFiles(record: StudioTaskRecord?, changed: List<String>?, project: List<String>): StudioFiles {
    if (changed == null) return StudioFiles(otherSvg = project.filter { it.isSvg() })
    val receipt = record?.takeIf { it.deliveryChangeId == it.changeId }?.delivery
    val delivered = (receipt?.get("files") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    val attributed = (changed + delivered).toSet()
    return StudioFiles(changed, delivered, project.filter { it.isSvg() && it !in attributed })
}

@Composable
internal fun rememberStudioFiles(
    uri: Uri?, record: StudioTaskRecord?, journal: ProjectChangeJournal, running: Boolean, revision: Int,
): StudioFiles {
    val context = LocalContext.current
    return key(uri, record?.changeId, running, revision) {
        produceState(StudioFiles()) {
            if (uri == null || running) return@produceState
            var changed: List<String>? = null
            try {
                if (record != null) {
                    changed = runInterruptible(Dispatchers.IO) {
                        journal.confirmedFiles(ProjectChangeJournal.projectKey(uri), record.changeId)
                    }
                    value = studioFiles(record, changed, emptyList())
                }
                val paths = runInterruptible(Dispatchers.IO) { AndroidProjectTree(context, uri).listFiles().map { it.path } }
                value = studioFiles(record, changed, paths)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                value = studioFiles(record, changed, emptyList()).copy(error = failure.message ?: "无法读取工程文件")
            }
        }.value
    }
}

@Composable
internal fun StudioProjectFileLinks(
    files: StudioFiles, enabled: Boolean, preview: String?, review: () -> Unit, open: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var allFiles by rememberSaveable(files.taskFiles) { mutableStateOf(false) }
    val paths = files.taskFiles
    if (paths.isNotEmpty()) Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (files.changed.isEmpty()) "交付文件" else "本次文件", Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall)
            if (files.changed.isNotEmpty()) StudioToolAction(StudioSymbol.Git, "变更审阅", enabled, review)
        }
        val names = remember(paths) { paths.groupingBy { it.substringAfterLast('/') }.eachCount() }
        val fileRow: @Composable (String) -> Unit = { path ->
            val name = path.substringAfterLast('/')
            ToolRow(name, if (path.isSvg()) StudioSymbol.Eye else StudioSymbol.Code,
                onClick = { allFiles = false; open(path) }, enabled = enabled, selected = preview == path,
                supporting = if ((names[name] ?: 0) > 1) path.substringBeforeLast('/', "") else null)
        }
        paths.take(3).forEach { path -> fileRow(path) }
        if (paths.size > 3) {
            TextButton(onClick = { allFiles = true }) { Text("全部 ${paths.size} 个文件") }
            if (allFiles) ToolDialogFrame("全部文件", StudioSymbol.Files, onDismiss = { allFiles = false }) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
                    items(paths) { path -> fileRow(path) }
                }
            }
        }
    }
    if (files.otherSvg.isNotEmpty()) {
        var menu by remember { mutableStateOf(false) }
        Box {
            StudioToolAction(StudioSymbol.Folder, "工程中的 SVG", enabled) { menu = true }
            DropdownMenu(menu, onDismissRequest = { menu = false }, containerColor = colors.surface,
                shape = MaterialTheme.shapes.medium) {
                files.otherSvg.forEach { path ->
                    DropdownMenuItem(text = {
                        Column {
                            Text(path.substringAfterLast('/'))
                            Text(path.substringBeforeLast('/', ""), style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }, onClick = { menu = false; open(path) })
                }
            }
        }
    }
    if (files.error != null) Text(files.error, color = colors.error, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun StudioPreviewPane(
    uri: Uri, path: String, revision: Int, onClose: () -> Unit, onEdit: () -> Unit, modifier: Modifier,
) = key(uri, path, revision) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var code by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var source by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            val document = runInterruptible(Dispatchers.IO) { AndroidProjectTree(context, uri).openEditorFile(path, null) }
            if (document.page.next == null) code = document.page.content else error = "文件较大，请打开文件分页查看"
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取文件"
        }
    }
    OutlinedCard(modifier, shape = MaterialTheme.shapes.large,
        colors = CardDefaults.outlinedCardColors(containerColor = colors.surface),
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 3.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StudioMark(StudioSymbol.File, Modifier.size(18.dp), colors.primary)
            Text(path.substringAfterLast('/'), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            StudioIconButton(StudioSymbol.Close, "关闭预览", onClick = onClose)
        }
        Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
            val content = code
            when {
                error != null -> Text(error.orEmpty(), color = colors.error)
                content == null -> CircularProgressIndicator()
                else -> StudioSwitch(source, "workspace preview", order = { if (it) 1 else 0 }) { showCode ->
                    if (showCode) StudioCodeField(path, content, onChange = {}, editable = false, modifier = Modifier.fillMaxSize())
                    else StudioSvgPreview(content, Modifier.fillMaxSize())
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            SingleChoiceSegmentedButtonRow {
                listOf("预览", "源码").forEachIndexed { index, label ->
                    SegmentedButton(selected = source == (index == 1), onClick = { source = index == 1 },
                        enabled = code != null, shape = SegmentedButtonDefaults.itemShape(index, 2), icon = {}) {
                        Text(label, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            StudioToolAction(StudioSymbol.Files, "打开文件", action = onEdit)
        }
    }
}

internal class BuildScreenshot(val uri: Uri?, val toggle: () -> Unit) {
    val label get() = if (uri == null) "选择运行截图" else "移除截图"
    val symbol get() = if (uri == null) StudioSymbol.Plus else StudioSymbol.Close
}

// The picker grant stays local to this build. It is never a model attachment or a verification result.
@Composable
internal fun rememberBuildScreenshot(artifact: ProjectApk?): BuildScreenshot = key(artifact?.file?.name) {
    var selected by rememberSaveable { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri?.scheme == "content") selected = uri
    }
    BuildScreenshot(selected) {
        if (selected != null) selected = null
        else picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
    }
}

@Composable
internal fun BuildScreenshotImage(uri: Uri, modifier: Modifier = Modifier.fillMaxWidth()) = key(uri) {
    val resolver = LocalContext.current.contentResolver
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(uri) {
        try {
            bitmap = runInterruptible(Dispatchers.IO) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                    val longest = maxOf(info.size.width, info.size.height)
                    if (longest > 1440) decoder.setTargetSampleSize((longest + 1439) / 1440)
                }.asImageBitmap()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            Log.w("AAH", "无法读取所选截图", failure)
            failed = true
        }
    }
    Box(modifier.padding(12.dp), contentAlignment = Alignment.Center) {
        val image = bitmap
        when {
            failed -> Text("无法读取截图，请移除后重选", color = MaterialTheme.colorScheme.error)
            image == null -> CircularProgressIndicator()
            else -> Image(image, contentDescription = "所选运行截图", modifier = Modifier.heightIn(max = 320.dp))
        }
    }
}

@Composable
internal fun StudioApkIcon(artifact: ProjectApk) {
    val pm = LocalContext.current.packageManager
    val bitmap = key(artifact.file) {
        produceState<ImageBitmap?>(null) {
            value = runInterruptible(Dispatchers.IO) {
                try {
                    val path = artifact.file.absolutePath
                    val info = pm.getPackageArchiveInfo(path, 0)?.applicationInfo ?: return@runInterruptible null
                    if (info.icon == 0) return@runInterruptible null
                    info.sourceDir = path
                    info.publicSourceDir = path
                    info.loadIcon(pm).toBitmap(120, 120).asImageBitmap()
                } catch (failure: RuntimeException) {
                    if (failure is CancellationException) throw failure
                    Log.w("AAH", "无法加载 APK 图标", failure)
                    null
                }
            }
        }.value
    }
    if (bitmap == null) StudioIconTile(StudioSymbol.Package, size = 42.dp, accented = true)
    else Image(bitmap, contentDescription = null, modifier = Modifier.size(44.dp))
}
