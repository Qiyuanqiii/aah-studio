package dev.aah

import dev.aah.lab.R

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in phone UI tests. The WebView is exercised on Android, not substituted with a DOM mock. */
@RunWith(AndroidJUnit4::class)
class StudioOfflinePreviewDeviceTest : StudioUiFixture() {
    @Test fun projectFileAnimatesOfflineAndSourceIsUnchanged() {
        requireFixture()
        val workspace = requireNotNull(app.getSharedPreferences("android-project", Context.MODE_PRIVATE)
            .getString("workspace_tree", null)?.let(Uri::parse)) { "Select a disposable workspace before this test." }
        assumeTrue("Run on a test installation with no selected project.", StudioOfflinePreviewFixture.project(app) == null)
        val name = "AAH-preview-" + UUID.randomUUID().toString().take(8)
        val project = ProjectRecoveryTools.createFixture(app, workspace, name, "dev.aah.preview.fixture", name)
        val fixture = html(LIVE, "#157df0")
        try {
            val tools = ProjectRecoveryTools.open(app, project, {}, {})
            tools.writeFile(PROJECT_FILE, fixture)
            runBlocking {
                suspendCoroutineUninterceptedOrReturn<Unit> { StudioOfflinePreviewFixture.open(app, project, name, it) }
            }
            withStudio(phone = true) {
                click(app.getString(R.string.studio_home_projects))
                click(app.getString(R.string.studio_home_project_files))
                for (directory in listOf("app", "src", "main", "assets")) click(directory)
                click(FILE)
                find("HTML 预览")
                find(LIVE)
                checkAnimationAndDisabledScript()
                click("查看源码")
                find("预览 HTML")
                waitForSourceOnly()
                click("预览 HTML")
                find(LIVE)
                assertEquals(fixture, tools.readFile(PROJECT_FILE))
            }
        } finally {
            if (StudioOfflinePreviewFixture.project(app) == project) {
                instrumentation.runOnMainSync { StudioOfflinePreviewFixture.forget(app, project) }
            }
            // Never delete the root of the user's workspace or any other project.
            assertTrue(DocumentsContract.getDocumentId(project) != DocumentsContract.getTreeDocumentId(workspace))
            assertTrue(DocumentsContract.deleteDocument(app.contentResolver, project))
        }
    }

    @Test fun archivedVersionsShowTheirOwnHtmlEvenWhenTheFilenameMatches() {
        requireFixture()
        val id = UUID.randomUUID().toString().take(8)
        val name = "AAH Preview fixture $id"
        val uri = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:AAH-$id")
        StudioOfflinePreviewFixture.versions(app, uri, name, FILE, html(ARCHIVED, "#e23a27"), html(LIVE, "#157df0")).use {
            withStudio(phone = true) {
                click(app.getString(R.string.studio_home_library))
                click(name)
                click("预览")
                find("文件预览")
                find(LIVE)
                assertVersionColor(Color.rgb(21, 125, 240))
                back()
                click("历史版本")
                click(versionLabel(1))
                click("预览")
                find("文件预览")
                find(ARCHIVED)
                assertVersionColor(Color.rgb(226, 58, 39))
                assertTrue("Preview must not reuse the latest archive's document", current().none { it.matches(LIVE) })
            }
        }
    }

    private fun requireFixture() {
        assumeTrue(args.getString("studioUi") == "true")
        assumeTrue(args.getString("studioOfflinePreview") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp < 600)
    }

    private fun versionLabel(number: Int): String {
        repeat(45) {
            current().firstNotNullOfOrNull { node -> node.text?.toString()?.takeIf { it.startsWith("版本 $number ") } }
                ?.let { return it }
            SystemClock.sleep(80)
        }
        error("Missing version $number.")
    }

    private fun waitForSourceOnly() {
        repeat(40) {
            if (webViewBounds() == null) return
            SystemClock.sleep(50)
        }
        assertNull("Preview renderer must leave the visible source-only UI", webViewBounds())
    }

    private fun webViewBounds(checkPolicy: Boolean = false): Rect? {
        var result: Rect? = null
        fun viewFrom(view: View): WebView? {
            if (!view.isShown || view.width <= 0 || view.height <= 0) return null
            if (view is WebView) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) viewFrom(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        instrumentation.runOnMainSync {
            val view = WindowInspector.getGlobalWindowViews().asReversed().firstNotNullOfOrNull(::viewFrom)
                ?: return@runOnMainSync
            if (checkPolicy) {
                assertFalse("Preview turns on JavaScript", view.settings.javaScriptEnabled)
                assertFalse("Preview can read local files", view.settings.allowFileAccess)
                assertFalse("Preview can access content providers", view.settings.allowContentAccess)
            }
            val rect = Rect()
            if (view.getGlobalVisibleRect(rect)) {
                val location = IntArray(2).also(view::getLocationOnScreen)
                val local = Rect()
                if (view.getLocalVisibleRect(local)) {
                    local.offset(location[0], location[1])
                    result = local
                }
            }
        }
        return result
    }

    private data class Patch(val count: Int, val center: Double)

    private fun colors(rect: Rect, vararg targets: Int): List<Patch> {
        val whole = requireNotNull(ui.takeScreenshot()) { "Screenshots must be enabled in this disposable test profile." }
        try {
            val crop = Rect(rect)
            assertTrue(crop.intersect(0, 0, whole.width, whole.height))
            val image = if (whole.config == Bitmap.Config.HARDWARE) whole.copy(Bitmap.Config.ARGB_8888, false)
                ?: error("Could not read the screenshot") else whole
            try {
                val pixels = IntArray(crop.width() * crop.height())
                image.getPixels(pixels, 0, crop.width(), crop.left, crop.top, crop.width(), crop.height())
                val count = IntArray(targets.size)
                val sum = LongArray(targets.size)
                pixels.forEachIndexed { index, color ->
                    for (i in targets.indices) {
                        val target = targets[i]
                        if (abs(Color.red(color) - Color.red(target)) <= 12 &&
                            abs(Color.green(color) - Color.green(target)) <= 12 &&
                            abs(Color.blue(color) - Color.blue(target)) <= 12
                        ) {
                            count[i]++
                            sum[i] += (index % crop.width()).toLong()
                        }
                    }
                }
                return targets.indices.map { i -> Patch(count[i], sum[i] / count[i].toDouble()) }
            } finally {
                if (image !== whole) image.recycle()
            }
        } finally { whole.recycle() }
    }

    private fun checkAnimationAndDisabledScript() {
        val bounds = requireNotNull(webViewBounds(checkPolicy = true))
        val css = Color.rgb(241, 174, 45)
        val svg = Color.rgb(117, 196, 255)
        val noScript = Color.rgb(19, 132, 92)
        val scriptRan = Color.rgb(234, 11, 243)
        val frames = (0..2).map { frame ->
            if (frame != 0) SystemClock.sleep(450)
            colors(bounds, css, svg, noScript, scriptRan)
        }
        assertTrue("The inline script changed the marker", frames.all { it[2].count > 24 && it[3].count == 0 })
        for ((index, label) in listOf("CSS", "SVG").withIndex()) {
            val positions = frames.map { it[index] }
            assertTrue("$label rectangle missing: $positions", positions.all { it.count > 24 })
            val span = positions.maxOf { it.center } - positions.minOf { it.center }
            assertTrue("$label did not visibly move: $positions", span > 4.0)
        }
    }

    private fun assertVersionColor(color: Int) {
        val bounds = requireNotNull(webViewBounds(checkPolicy = true))
        assertTrue("Version marker color missing", colors(bounds, color).single().count > 24)
    }

    private fun html(title: String, history: String) = """
        <!doctype html>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <style>
          body { margin: 0; background: #080e1a; color: white }
          h2 { margin: 4px; font: 16px sans-serif }
          #safety { width: 45px; height: 14px; background: #13845c }
          #css { margin-top: 5px; width: 30px; height: 18px; background: #f1ae2d;
            animation: sweep 3.2s linear infinite alternate }
          @keyframes sweep { from { transform: translateX(4px) } to { transform: translateX(125px) } }
          #history { width: 40px; height: 15px; background: $history }
        </style>
        <h2>$title</h2>
        <div id="safety"></div><div id="css"></div>
        <svg xmlns="http://www.w3.org/2000/svg" width="175" height="36">
          <rect x="4" y="3" width="28" height="21" fill="#75c4ff">
            <animate attributeName="x" from="4" to="125" dur="3.2s" repeatCount="indefinite"/>
          </rect>
        </svg>
        <div id="history"></div>
        <script>document.getElementById('safety').style.background = '#ea0bf3';</script>
    """.trimIndent()

    private companion object {
        const val FILE = "offline-preview-fixture.html"
        const val PROJECT_FILE = "app/src/main/assets/" + FILE
        const val LIVE = "Preview fixture current"
        const val ARCHIVED = "Preview fixture original"
    }
}
