package dev.aah.lab

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException

@SuppressLint("SetJavaScriptEnabled")
internal suspend fun searchInDeviceWebView(
    activity: ComponentActivity,
    url: Uri,
    query: String,
    engine: String,
): List<String> = withContext(Dispatchers.Main.immediate) {
    val page = when (engine) {
        "baidu" -> SearchPage(
            "百度", listOf("www.baidu.com", "m.baidu.com"), "/s", listOf("wd", "word"),
            listOf("content_left", "results"),
        )
        "bing" -> SearchPage(
            "Bing", listOf("www.bing.com", "cn.bing.com"), "/search", listOf("q"), listOf("b_results"),
        )
        else -> error("请选择 baidu 或 bing")
    }
    require(page.matches(url, query)) { "浏览器搜索地址与搜索词不一致" }
    check(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        !activity.isFinishing && !activity.isDestroyed) { "请返回 AAH 前台后重试" }

    val result = CompletableDeferred<List<String>>()
    val stop = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) { result.complete(emptyList()) }
    }
    var committed = false
    var rendererGone = false
    val webView = WebView(activity)
    val dialog = AlertDialog.Builder(activity)
        .setTitle(page.title)
        .setView(webView)
        .setNegativeButton(android.R.string.cancel, null)
        .create()
    try {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && !page.matches(request.url, query)

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                committed = false
                if (!page.matches(Uri.parse(url), query)) {
                    view.stopLoading()
                    result.complete(emptyList())
                }
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                committed = page.matches(Uri.parse(url), query)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) result.complete(emptyList())
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                rendererGone = true
                result.complete(emptyList())
                return true
            }
        }
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener { result.complete(emptyList()) }
        activity.lifecycle.addObserver(stop)
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        webView.loadUrl(url.toString())

        val script = page.resultScript(query)
        fun searchPageIsVisible(): Boolean = committed && dialog.isShowing && webView.isShown &&
            webView.url?.let { page.matches(Uri.parse(it), query) } == true

        withTimeoutOrNull(20_000) {
            val observation = launch {
                while (!result.isCompleted) {
                    if (searchPageIsVisible()) {
                        val lines = webView.readResultLines(script)
                        if (lines.isNotEmpty() && searchPageIsVisible()) {
                            webView.awaitVisualState()
                            delay(350)
                            if (searchPageIsVisible()) result.complete(lines)
                        }
                    }
                    delay(250)
                }
            }
            try {
                result.await()
            } finally {
                observation.cancel()
            }
        }.orEmpty()
    } finally {
        activity.lifecycle.removeObserver(stop)
        dialog.setOnDismissListener(null)
        dialog.dismiss()
        if (!rendererGone) webView.stopLoading()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
    }
}

private data class SearchPage(
    val title: String,
    val hosts: List<String>,
    val path: String,
    val queryKeys: List<String>,
    val resultIds: List<String>,
) {
    fun matches(url: Uri, query: String): Boolean {
        if (url.scheme != "https" || url.userInfo != null || url.port !in listOf(-1, 443) ||
            hosts.none { it.equals(url.host, ignoreCase = true) } || url.encodedPath != path) return false
        val normalized = url.buildUpon().encodedQuery(url.encodedQuery?.replace("+", "%20") ?: return false).build()
        return queryKeys.flatMap(normalized::getQueryParameters).singleOrNull() == query
    }

    fun resultScript(query: String): String {
        val args = JSONArray(listOf(JSONArray(hosts), path, JSONArray(queryKeys), query, JSONArray(resultIds)))
        return "$VISIBLE_RESULTS($args)"
    }
}

private suspend fun WebView.readResultLines(script: String): List<String> = suspendCancellableCoroutine { continuation ->
    evaluateJavascript(script) { value ->
        if (continuation.isActive) continuation.resume(parseResultLines(value))
    }
}

private fun parseResultLines(value: String?): List<String> = try {
    val lines = value?.let(::JSONArray)
    if (lines == null) emptyList() else (0 until minOf(lines.length(), 30)).mapNotNull { index ->
        (lines.opt(index) as? String)?.take(300)?.trim()?.takeIf(String::isNotEmpty)
    }
} catch (_: JSONException) {
    emptyList()
}

private suspend fun WebView.awaitVisualState() = suspendCancellableCoroutine<Unit> { continuation ->
    postVisualStateCallback(0, object : WebView.VisualStateCallback() {
        override fun onComplete(requestId: Long) {
            if (continuation.isActive) continuation.resume(Unit)
        }
    })
}

private const val VISIBLE_RESULTS = """
    (([hosts, path, queryKeys, query, resultIds]) => {
        const url = new URL(location.href);
        const queries = queryKeys.flatMap(key => url.searchParams.getAll(key));
        if (url.protocol !== 'https:' || !hosts.includes(url.hostname) || url.port || url.username || url.password ||
            url.pathname !== path || queries.length !== 1 || queries[0] !== query) return [];
        const region = resultIds.map(id => document.getElementById(id)).find(Boolean);
        if (!region) return [];

        function visible(element) {
            const rect = element.getBoundingClientRect();
            const left = Math.max(0, rect.left), top = Math.max(0, rect.top);
            const right = Math.min(innerWidth, rect.right), bottom = Math.min(innerHeight, rect.bottom);
            if (right <= left || bottom <= top) return false;
            for (let node = element; node; node = node.parentElement) {
                const style = getComputedStyle(node);
                if (style.visibility !== 'visible' || Number(style.opacity) === 0) return false;
            }
            return element.contains(document.elementFromPoint((left + right) / 2, (top + bottom) / 2));
        }

        function line(element) {
            return (element.innerText || '').trim().replace(/\s+/g, ' ').slice(0, 300);
        }

        const links = region.querySelectorAll('a[href]');
        let hasResultLink = false;
        for (let i = 0; i < Math.min(links.length, 600); i++) {
            const anchor = links[i];
            const href = anchor.getAttribute('href').trim();
            if (href && !href.startsWith('#') && /^https?:\/\//i.test(anchor.href) && visible(anchor) && line(anchor)) {
                hasResultLink = true;
                break;
            }
        }
        if (!hasResultLink) return [];

        const candidates = region.querySelectorAll('a[href], h2, h3, h4, p, address, li, span, div');
        const lines = new Set();
        for (let i = 0; i < Math.min(candidates.length, 800) && lines.size < 30; i++) {
            const candidate = candidates[i];
            if (candidate.matches('li, span, div') && candidate.children.length > 0) continue;
            if (!visible(candidate)) continue;
            const text = line(candidate);
            if (text) lines.add(text);
        }
        return Array.from(lines);
    })
"""
