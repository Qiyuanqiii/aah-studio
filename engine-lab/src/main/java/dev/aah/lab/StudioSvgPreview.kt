package dev.aah.lab

import android.util.Base64
import android.webkit.WebView
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView

@Composable
internal fun StudioSvgPreview(svg: String, modifier: Modifier = Modifier) {
    val background = MaterialTheme.colorScheme.surfaceContainerLow.toArgb()
    val image = remember(svg) {
        Base64.encodeToString(svg.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }
    BoxWithConstraints(modifier.clip(MaterialTheme.shapes.medium)) {
        val width = maxWidth.value.toInt().coerceAtLeast(1)
        val height = maxHeight.value.toInt().coerceAtLeast(1)
        val html = remember(image, width, height) {
            """
                <!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'">
                <style>body{margin:0;overflow:hidden}img{display:block;object-fit:contain}</style>
                </head><body><img width="$width" height="$height" src="data:image/svg+xml;base64,$image" alt="SVG 图像"></body></html>
            """.trimIndent()
        }
        key(html) {
            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = false
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.blockNetworkLoads = true
                        isVerticalScrollBarEnabled = false
                        isHorizontalScrollBarEnabled = false
                        loadDataWithBaseURL("https://aah-preview.invalid/", html, "text/html", "UTF-8", null)
                    }
                },
                modifier = Modifier.fillMaxSize(),
                update = { it.setBackgroundColor(background) },
                onRelease = { it.destroy() },
            )
        }
    }
}
