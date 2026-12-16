package dev.aah.lab

import android.content.Context
import android.net.Uri
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.ByteArrayInputStream
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val MAX_OFFLINE_PREVIEW_BYTES = 1024 * 1024

internal enum class OfflinePreviewKind {
    HTML, SVG;

    companion object {
        fun fromPath(path: String): OfflinePreviewKind? = when {
            path.endsWith(".svg", ignoreCase = true) -> SVG
            path.endsWith(".html", ignoreCase = true) || path.endsWith(".htm", ignoreCase = true) -> HTML
            else -> null
        }
    }
}

internal sealed interface OfflinePreviewDocument {
    data class Ready(val markup: String) : OfflinePreviewDocument
    data class Unavailable(val message: String) : OfflinePreviewDocument
}

private const val PREVIEW_CSP = "default-src 'none'; script-src 'none'; connect-src 'none'; " +
    "object-src 'none'; frame-src 'none'; worker-src 'none'; media-src 'none'; " +
    "base-uri 'none'; form-action 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:"

// Only the app's frame and style are on the top page. The authored HTML is parsed in an
// opaque-origin, scriptless frame. An attribute-escaped srcdoc is not concatenated to the top DOM.
internal fun prepareOfflinePreview(path: String, content: String): OfflinePreviewDocument {
    val kind = OfflinePreviewKind.fromPath(path)
        ?: return OfflinePreviewDocument.Unavailable("此格式不支持离线预览")
    if (content.isBlank()) return OfflinePreviewDocument.Unavailable("文件为空")
    if (content.length > MAX_OFFLINE_PREVIEW_BYTES) return previewTooLarge()
    val bytes = content.toByteArray(Charsets.UTF_8)
    if (bytes.size > MAX_OFFLINE_PREVIEW_BYTES) return previewTooLarge()

    val embedded = when (kind) {
        OfflinePreviewKind.HTML -> {
            if (!isHtmlPreviewDocument(content))
                return OfflinePreviewDocument.Unavailable("未找到有效的 HTML 文档开头，请查看源码")
            // This self-contained preview has no use for link or HTTP-equivalent
            // directives. Some browser hints do not use the resource interceptor.
            if (content.contains("<link", ignoreCase = true) || content.contains("http-equiv", ignoreCase = true))
                return OfflinePreviewDocument.Unavailable("文件包含链接资源或网页控制属性，请查看源码")
            """<iframe sandbox="" title="HTML 文档" srcdoc="${escapePreviewAttribute(content)}"></iframe>"""
        }
        OfflinePreviewKind.SVG -> {
            // The XML check rejects document type declarations. SVG remains an image, never
            // an independently navigable document, including when it contains animation.
            try { checkSvgDocument(content) }
            catch (_: Exception) { return OfflinePreviewDocument.Unavailable("无法解析 SVG 图形，请查看源码") }
            val encoded = Base64.getEncoder().encodeToString(bytes)
            """<img src="data:image/svg+xml;base64,$encoded" alt="SVG 图形">"""
        }
    }
    val shell = """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
            <meta http-equiv="Content-Security-Policy" content="$PREVIEW_CSP">
            <meta http-equiv="x-dns-prefetch-control" content="off">
            <meta name="referrer" content="no-referrer">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <style>
                html,body{width:100%;height:100%;margin:0;overflow:hidden}
                iframe,img{display:block;width:100%;height:100%;border:0}
                img{object-fit:contain}
            </style></head><body>""".trimIndent()
    return OfflinePreviewDocument.Ready("$shell$embedded</body></html>")
}

private fun previewTooLarge() = OfflinePreviewDocument.Unavailable("预览上限为 1 MiB，请分页查看源码")

/** An extension alone does not turn arbitrary text, XML or a binary export into an HTML page. */
private fun isHtmlPreviewDocument(text: String): Boolean {
    var start = 0
    fun skipSpace() {
        while (start < text.length && (text[start].isWhitespace() || text[start] == '\uFEFF')) start++
    }
    skipSpace()
    // Generators sometimes emit one or more header comments before the document.
    while (text.startsWith("<!--", start)) {
        val end = text.indexOf("-->", start + 4)
        if (end < 0) return false
        start = end + 3
        skipSpace()
    }
    fun tag(name: String) = text.regionMatches(start, name, 0, name.length, ignoreCase = true) &&
        text.getOrNull(start + name.length)?.let { it == '>' || it.isWhitespace() } == true
    if (tag("<html") || tag("<head") || tag("<body")) return true
    val opener = "<!doctype"
    if (!text.regionMatches(start, opener, 0, opener.length, ignoreCase = true)) return false
    start += opener.length
    if (text.getOrNull(start)?.isWhitespace() != true) return false
    skipSpace()
    return tag("html")
}

private fun escapePreviewAttribute(value: String) = buildString(value.length + 64) {
    for (ch in value) when (ch) {
        '&' -> append("&amp;")
        '"' -> append("&quot;")
        '<' -> append("&lt;")
        '>' -> append("&gt;")
        else -> append(ch)
    }
}

@Composable
internal fun StudioOfflinePreview(path: String, content: String, modifier: Modifier = Modifier) = key(path, content) {
    var document by remember { mutableStateOf<OfflinePreviewDocument?>(null) }
    var rendererFailed by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val background = colors.surfaceContainerLow.toArgb()
    LaunchedEffect(Unit) {
        document = withContext(Dispatchers.Default) { prepareOfflinePreview(path, content) }
    }
    Box(modifier.clip(MaterialTheme.shapes.medium), contentAlignment = Alignment.Center) {
        when (val result = document) {
            null -> CircularProgressIndicator()
            is OfflinePreviewDocument.Unavailable -> Text(result.message, Modifier.padding(12.dp), color = colors.onSurfaceVariant)
            is OfflinePreviewDocument.Ready -> if (rendererFailed) {
                Text("此设备暂时无法渲染预览，请查看源码", Modifier.padding(12.dp), color = colors.onSurfaceVariant)
            } else {
                AndroidView(
                    factory = { context -> OfflinePreviewHost(context) { rendererFailed = true }.apply { show(result.markup) } },
                    modifier = Modifier.fillMaxSize(),
                    update = { it.setPreviewBackground(background) },
                    onRelease = { it.release() },
                )
            }
        }
    }
}

private class OfflinePreviewHost(context: Context, private val onFailure: () -> Unit) : FrameLayout(context) {
    private var web: WebView? = null
    private var released = false

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    fun show(markup: String) {
        try {
            val view = WebView(context).also { web = it }
            view.settings.apply {
                javaScriptEnabled = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                allowFileAccess = false
                allowContentAccess = false
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
                blockNetworkLoads = true
                blockNetworkImage = true
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                domStorageEnabled = false
                databaseEnabled = false
                setGeolocationEnabled(false)
                // This view never navigates to real origins. Do not make a Safe Browsing lookup.
                safeBrowsingEnabled = false
            }
            view.isSaveEnabled = false
            view.isHorizontalScrollBarEnabled = false
            view.isVerticalScrollBarEnabled = false
            view.setOnLongClickListener { true }
            view.setDownloadListener { _, _, _, _, _ -> }
            view.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) =
                    callback.invoke(origin, false, false)
                override fun onShowFileChooser(
                    webView: WebView,
                    filePathCallback: ValueCallback<Array<Uri>>,
                    fileChooserParams: FileChooserParams,
                ): Boolean {
                    filePathCallback.onReceiveValue(null)
                    return true
                }
            }
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val url = request.url
                    if (url.scheme == "data" || url.scheme == "about" && url.schemeSpecificPart in setOf("blank", "srcdoc"))
                        return null
                    return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                        mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) fail()
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    fail()
                    return true
                }
            }
            // No bridge, storage, popup host, download action, document/content scheme, or base
            // derived from a project path. The app injects this one in-memory page itself.
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            view.loadDataWithBaseURL("https://aah-preview.invalid/", markup, "text/html", "UTF-8", null)
        } catch (_: RuntimeException) {
            fail()
        }
    }

    fun setPreviewBackground(color: Int) {
        setBackgroundColor(color)
        web?.setBackgroundColor(color)
    }

    private fun fail() {
        if (released) return
        release()
        onFailure()
    }

    fun release() {
        if (released) return
        released = true
        val view = web ?: return
        web = null
        removeView(view)
        view.stopLoading()
        view.destroy()
    }
}
