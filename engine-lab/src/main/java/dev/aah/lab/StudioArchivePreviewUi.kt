package dev.aah.lab

import android.content.ActivityNotFoundException
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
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
    val picker = rememberLauncherForActivityResult(PickStudioLocalPreview()) { uri ->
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
    var directory by remember(archive) { mutableStateOf(ArchiveDirectoryWindow("")) }
    var source by remember(archive) { mutableStateOf<StudioArchiveEntry?>(null) }
    fun up() {
        if (source != null) source = null
        else directory.parent?.let { directory = it } ?: close()
    }
    ToolDialogFrame("ZIP 预览", StudioSymbol.Package, close, fullScreen = true,
        onBack = if (source != null || directory.parent != null) ::up else null, onRequestDismiss = ::up) {
        Text(archive.displayName, style = MaterialTheme.typography.titleMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("${Formatter.formatShortFileSize(context, archive.byteCount)} · 只读，不解压、不发送",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        val entry = source
        if (entry != null) StudioArchiveSource(archive, entry, Modifier.weight(1f).fillMaxWidth())
        else StudioArchiveDirectory(archive, directory, Modifier.weight(1f).fillMaxWidth()) {
            if (it.isDirectory) directory = ArchiveDirectoryWindow(it.path, directory) else if (it.canReadText) source = it
        }
    }
}

// Keep only the directory chain in the active ZIP. Popping a child discards it;
// a member view leaves its directory's loaded page and scroll position intact.
internal class ArchiveDirectoryWindow(val path: String, val parent: ArchiveDirectoryWindow? = null) {
    val listState by lazy(LazyThreadSafetyMode.NONE) { LazyListState() }
    var page by mutableStateOf(StudioArchivePage(emptyList()))
        private set
    var requestedOffset by mutableIntStateOf(0)
        private set
    var loadedOffset by mutableIntStateOf(-1)
        private set

    fun requestNext(offset: Int) {
        if (offset == page.nextOffset) requestedOffset = offset
    }

    fun receive(offset: Int, result: StudioArchivePage) {
        if (offset != requestedOffset || offset == loadedOffset) return
        page = if (offset == 0) result else StudioArchivePage(page.entries + result.entries, result.nextOffset)
        loadedOffset = offset
    }
}

@Composable
private fun StudioArchiveDirectory(
    archive: StudioArchivePreview, directory: ArchiveDirectoryWindow, modifier: Modifier, open: (StudioArchiveEntry) -> Unit,
) = key(directory) {
    val context = LocalContext.current
    var retry by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    val offset = directory.requestedOffset
    val pending = directory.loadedOffset != offset
    LaunchedEffect(offset, retry) {
        if (!pending) return@LaunchedEffect
        error = null
        try {
            val page = runInterruptible(Dispatchers.IO) { archive.list(directory.path, offset) }
            directory.receive(offset, page)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = archivePreviewError(failure)
        }
    }
    val page = directory.page
    Column(modifier) {
        Text(directory.path.ifEmpty { "根目录" }, style = MaterialTheme.typography.labelLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = directory.listState, contentPadding = PaddingValues(vertical = 4.dp)) {
            items(page.entries, key = StudioArchiveEntry::path) { entry ->
                val size = Formatter.formatShortFileSize(context, entry.bytes)
                ToolRow(
                    entry.name, if (entry.isDirectory) StudioSymbol.Folder else StudioSymbol.File, { open(entry) },
                    if (entry.isDirectory) "目录" else if (entry.canReadText) "$size · 文本" else "$size · 仅显示文件信息",
                    enabled = entry.isDirectory || entry.canReadText,
                )
            }
            if (pending && error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            else if (error != null) item {
                ToolNotice(error.orEmpty(), error = true)
                TextButton(onClick = { retry++ }) { Text("重试") }
            } else if (page.entries.isEmpty()) item { Text("此目录没有可显示的条目", Modifier.padding(vertical = 12.dp)) }
            else page.nextOffset?.let { target ->
                item { TextButton(onClick = { directory.requestNext(target) }) { Text("继续加载") } }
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
                    StudioCodeField(entry.path, content, onChange = {}, editable = false, firstLine = text.firstLine(page),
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
