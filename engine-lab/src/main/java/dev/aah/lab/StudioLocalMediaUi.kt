package dev.aah.lab

import android.content.ActivityNotFoundException
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

@Composable
internal fun rememberStudioLocalMediaPicker(report: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    var selected by remember { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(PickStudioLocalPreview()) { uri ->
        if (uri != null) {
            if (uri.scheme == "content") selected = uri
            else report("请从系统文件选择器选择本地音视频")
        }
    }
    selected?.let { uri ->
        StudioLocalMediaDialog(uri, open = { StudioLocalMedia.openSelected(context, uri) }) { selected = null }
    }
    return {
        try {
            picker.launch(arrayOf("audio/*", "video/*"))
        } catch (_: ActivityNotFoundException) {
            report("找不到系统文件选择器")
        }
    }
}

@Composable
internal fun StudioLocalMediaDialog(
    identity: Any,
    open: () -> StudioLocalMedia,
    close: () -> Unit,
) = key(identity) {
    val context = LocalContext.current
    var media by remember { mutableStateOf<StudioLocalMedia?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        val owned = AtomicReference<StudioLocalMedia>()
        try {
            // Acquisition and ownership are atomic across a dispatcher handoff. Neither the
            // original URI nor the snapshot is retained after leaving this local preview.
            media = runInterruptible(Dispatchers.IO) { open().also(owned::set) }
            awaitCancellation()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = (failure as? StudioLocalMediaException)?.message ?: "无法打开此音视频文件"
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { owned.getAndSet(null)?.close() } }
        }
    }
    ToolDialogFrame("本地音视频", StudioSymbol.Play, close, fullScreen = true) {
        val opened = media
        val failure = error
        if (opened != null) {
            Text(opened.displayName, style = MaterialTheme.typography.titleMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("${Formatter.formatShortFileSize(context, opened.byteCount)} · 仅本机播放，不发送",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            StudioLocalMediaPlayer(opened, Modifier.weight(1f).fillMaxWidth())
        } else Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            if (failure != null) ToolNotice(failure, error = true) else CircularProgressIndicator()
        }
    }
}
