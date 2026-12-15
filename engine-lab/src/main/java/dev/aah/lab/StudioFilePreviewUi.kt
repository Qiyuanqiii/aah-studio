package dev.aah.lab

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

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
    source: @Composable () -> Unit,
) {
    if (!previewAvailable) Box(modifier) { source() }
    else StudioSwitch(preview, "offline preview and source", modifier, order = { if (it) 0 else 1 }) { showPreview ->
        if (showPreview) {
            // Do not keep a WebView alive behind the outgoing transition on the source tab.
            if (LocalStudioActive.current) StudioOfflinePreview(path, content, Modifier.fillMaxSize())
        } else source()
    }
}

@Composable
internal fun StudioPreviewPagedNotice(modifier: Modifier = Modifier) {
    Text(STUDIO_PREVIEW_PAGED, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall)
}
