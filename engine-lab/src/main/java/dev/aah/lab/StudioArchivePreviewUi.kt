package dev.aah.lab

import android.content.ActivityNotFoundException
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

// A one-off picker grant stays in this composition. It is not a project attachment,
// a persisted URI permission, a model input, or a way to import files into a project.
@Composable
internal fun rememberStudioLocalArchivePicker(report: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    var selected by remember { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            if (uri.scheme == "content") selected = uri
            else report("请从系统文件选择器选择一个 ZIP 文件")
        }
    }
    selected?.let { uri ->
        StudioArchivePreviewDialog(uri, open = { StudioArchivePreview.openSelected(context, uri) }) { selected = null }
    }
    return {
        try {
            picker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
        } catch (_: ActivityNotFoundException) {
            report("找不到系统文件选择器")
        }
    }
}

@Composable
internal fun StudioArchivePreviewDialog(
    identity: Any,
    open: () -> StudioArchivePreview,
    close: () -> Unit,
) = key(identity) {
    var archive by remember { mutableStateOf<StudioArchivePreview?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        // A dispatcher can discard a completed result when the dialog closes during IO.
        // Take ownership on the IO side before resuming and release it even on cancellation.
        val owned = AtomicReference<StudioArchivePreview>()
        try {
            archive = runInterruptible(Dispatchers.IO) { open().also(owned::set) }
            awaitCancellation()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = archivePreviewError(failure)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { owned.getAndSet(null)?.close() } }
        }
    }
    val opened = archive
    if (opened != null) StudioArchiveBrowser(opened, close)
    else ToolDialogFrame("ZIP 预览", StudioSymbol.Package, close, fullScreen = true) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val failure = error
            if (failure == null) CircularProgressIndicator()
            else ToolNotice(failure, error = true)
        }
    }
}

private fun archivePreviewError(failure: Exception): String =
    (failure as? StudioArchivePreviewException)?.message ?: "无法读取 ZIP 文件"

@Composable
private fun StudioArchiveBrowser(archive: StudioArchivePreview, close: () -> Unit) {
    val context = LocalContext.current
    var directory by remember(archive) { mutableStateOf("") }
    var source by remember(archive) { mutableStateOf<StudioArchiveEntry?>(null) }
    fun up() {
        if (source != null) source = null
        else if (directory.isNotEmpty()) directory = directory.substringBeforeLast('/', "")
        else close()
    }
    ToolDialogFrame("ZIP 预览", StudioSymbol.Package, close, fullScreen = true,
        onBack = if (source != null || directory.isNotEmpty()) ::up else null, onRequestDismiss = ::up) {
        Text(archive.displayName, style = MaterialTheme.typography.titleMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("${Formatter.formatShortFileSize(context, archive.byteCount)} · 只读，不解压、不发送",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        val entry = source
        if (entry != null) StudioArchiveSource(archive, entry, Modifier.weight(1f).fillMaxWidth())
        else StudioArchiveDirectory(archive, directory, Modifier.weight(1f).fillMaxWidth()) {
            if (it.isDirectory) directory = it.path else if (it.canReadText) source = it
        }
    }
}

@Composable
private fun StudioArchiveDirectory(
    archive: StudioArchivePreview, directory: String, modifier: Modifier, open: (StudioArchiveEntry) -> Unit,
) = key(archive, directory) {
    val context = LocalContext.current
    var entries by remember { mutableStateOf(emptyList<StudioArchiveEntry>()) }
    var offset by remember { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    var next by remember { mutableStateOf<Int?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(offset, retry) {
        loading = true
        error = null
        try {
            val requested = offset
            val page = runInterruptible(Dispatchers.IO) { archive.list(directory, requested) }
            entries = (if (requested == 0) page.entries else entries + page.entries).distinctBy(StudioArchiveEntry::path)
            next = page.nextOffset
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = archivePreviewError(failure)
        } finally {
            loading = false
        }
    }
    Column(modifier) {
        Text(directory.ifEmpty { "根目录" }, style = MaterialTheme.typography.labelLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 4.dp)) {
            items(entries, key = StudioArchiveEntry::path) { entry ->
                val size = Formatter.formatShortFileSize(context, entry.bytes)
                ToolRow(
                    entry.name, if (entry.isDirectory) StudioSymbol.Folder else StudioSymbol.File, { open(entry) },
                    if (entry.isDirectory) "目录" else if (entry.canReadText) "$size · 文本" else "$size · 仅显示文件信息",
                    enabled = entry.isDirectory || entry.canReadText,
                )
            }
            if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            else if (error != null) item {
                ToolNotice(error.orEmpty(), error = true)
                TextButton(onClick = { retry++ }) { Text("重试") }
            } else if (entries.isEmpty()) item { Text("此目录没有可显示的条目", Modifier.padding(vertical = 12.dp)) }
            else next?.let { target ->
                item { TextButton(onClick = { if (next == target) { next = null; offset = target } }) { Text("继续加载") } }
            }
        }
    }
}

@Composable
private fun StudioArchiveSource(
    archive: StudioArchivePreview, entry: StudioArchiveEntry, modifier: Modifier,
) = key(archive, entry.path) {
    val result by produceState<Result<StudioArchiveText>?>(null) {
        value = try { Result.success(runInterruptible(Dispatchers.IO) { archive.readText(entry.path) }) }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { Result.failure(failure) }
    }
    var page by remember { mutableIntStateOf(1) }
    Column(modifier) {
        Text(entry.path, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val read = result
        val text = read?.getOrNull()
        when {
            read == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            text == null -> ToolNotice(archivePreviewError(read.exceptionOrNull() as? Exception
                ?: StudioArchivePreviewException("无法读取 ZIP 文本")), error = true)
            else -> {
                val content = remember(text, page) { text.page(page) }
                if (content.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text("空文件") }
                else key(page) {
                    // Every archive entry, including HTML and SVG, stays in the source viewer.
                    StudioCodeField(entry.path, content, onChange = {}, editable = false,
                        modifier = Modifier.weight(1f).fillMaxWidth())
                }
                if (text.pageCount > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    StudioIconButton(StudioSymbol.Back, "上一页", enabled = page > 1,
                        onClick = { if (page > 1) page-- })
                    Text("第 $page / ${text.pageCount} 页", style = MaterialTheme.typography.labelLarge)
                    StudioIconButton(StudioSymbol.Chevron, "下一页", enabled = page < text.pageCount,
                        onClick = { if (page < text.pageCount) page++ })
                }
            }
        }
    }
}
