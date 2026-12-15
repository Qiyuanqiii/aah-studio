package dev.aah.lab

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal val String.hasOfflinePreview: Boolean
    get() = OfflinePreviewKind.fromPath(this) != null

internal const val STUDIO_PREVIEW_PAGED = "文件超过单次预览范围，请分页查看源码。"

/** The same preview/source switch serves the project editor, tool desk and immutable works. */
@Composable
internal fun StudioFilePreviewModes(
    path: String,
    preview: Boolean,
    onPreview: (Boolean) -> Unit,
    enabled: Boolean = true,
    compact: Boolean = false,
) {
    val kind = OfflinePreviewKind.fromPath(path) ?: return
    if (compact) {
        StudioIconButton(
            if (preview) StudioSymbol.Code else StudioSymbol.Eye,
            if (preview) "查看源码" else "预览 ${kind.name}",
            enabled = enabled,
            onClick = { onPreview(!preview) },
        )
    } else {
        StudioChoices(listOf("预览", "源码"), selected = if (preview) 0 else 1, enabled = enabled) {
            onPreview(it == 0)
        }
    }
}

@Composable
internal fun StudioFilePreviewBody(
    path: String,
    content: String,
    previewAvailable: Boolean,
    preview: Boolean,
    modifier: Modifier = Modifier.fillMaxSize(),
    loadAssets: ((String, String) -> StudioWebAssetLoad)? = null,
    assetsNotice: String = "部分工程相对路径资源无法读取，仅显示可用内容。",
    source: @Composable () -> Unit,
) {
    if (!previewAvailable) Box(modifier) { source() }
    else StudioSwitch(preview, "offline preview and source", modifier, order = { if (it) 0 else 1 }) { showPreview ->
        if (showPreview) {
            // The outgoing tab gets neither a WebView nor a reader for potentially private files.
            if (LocalStudioActive.current) {
                val ready = if (loadAssets != null && OfflinePreviewKind.fromPath(path) == OfflinePreviewKind.HTML) {
                    key(path, content) {
                        produceState<StudioWebAssetLoad?>(null) {
                            value = try { runInterruptible(Dispatchers.IO) { loadAssets(path, content) } }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { StudioWebAssetLoad(incomplete = true) }
                        }.value
                    }
                } else StudioWebAssetLoad()
                if (ready == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                } else Column(Modifier.fillMaxSize()) {
                    if (ready.incomplete) Text(assetsNotice, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    StudioOfflinePreview(path, content,
                        Modifier.weight(1f).fillMaxWidth(), assets = ready.assets)
                }
            }
        } else source()
    }
}

@Composable
internal fun StudioPreviewPagedNotice(modifier: Modifier = Modifier) {
    Text(STUDIO_PREVIEW_PAGED, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall)
}
