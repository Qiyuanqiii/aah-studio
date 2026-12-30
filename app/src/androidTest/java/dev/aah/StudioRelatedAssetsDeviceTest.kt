package dev.aah

import dev.aah.lab.R

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.provider.DocumentsContract
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real WebView rendering on Android. Run only on an isolated preview-test installation. */
@RunWith(AndroidJUnit4::class)
class StudioRelatedAssetsDeviceTest : StudioUiFixture() {
    @Test fun htmlCanReadLocalCssAndImagesButNotAnotherDirectory() {
        requireFixture()
        val workspace = requireNotNull(app.getSharedPreferences("android-project", Context.MODE_PRIVATE)
            .getString("workspace_tree", null)?.let(Uri::parse)) { "Select a disposable workspace for the fixture." }
        val name = "AAH-assets-" + UUID.randomUUID().toString().take(8)
        val project = ProjectRecoveryTools.createFixture(app, workspace, name, "dev.aah.preview.assets", name)
        try {
            val scene = document(project, DocumentsContract.Document.MIME_TYPE_DIR, "scene")
            val images = document(scene, DocumentsContract.Document.MIME_TYPE_DIR, "images")
            write(scene, "text/html", "index.html", """
                <!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                <title>Related assets fixture</title><link rel="stylesheet" href="layout.css">
                <link rel="stylesheet" href="../outside-sheet.css">
                <h2>Related assets fixture</h2>
                <div id="css-swatch"></div><img src="images/swatch.png" alt="Local fixture image" width="70" height="26">
                <div id="blocked"></div>
            """.trimIndent().toByteArray())
            write(scene, "text/css", "layout.css", """
                body{background:#09121d;color:white;font:16px sans-serif;margin:8px}
                h2{font-size:16px} #css-swatch{width:70px;height:20px;background:#16a4b8}
                #blocked{width:70px;height:20px;background:#c16521}
            """.trimIndent().toByteArray())
            write(project, "text/css", "outside-sheet.css", "#blocked{background:#f9029a}".toByteArray())
            val image = Bitmap.createBitmap(28, 12, Bitmap.Config.ARGB_8888)
            val imageBytes = try {
                image.eraseColor(Color.rgb(46, 179, 107))
                ByteArrayOutputStream().use { buffer ->
                    assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, buffer))
                    buffer.toByteArray()
                }
            } finally { image.recycle() }
            write(images, "image/png", "swatch.png", imageBytes)
            runBlocking {
                suspendCoroutineUninterceptedOrReturn<Unit> { StudioOfflinePreviewFixture.open(app, project, name, it) }
            }
            withStudio(phone = true) {
                click(app.getString(R.string.studio_home_projects))
                click(app.getString(R.string.studio_home_project_files))
                click("scene")
                click("index.html")
                find("HTML 预览")
                find("Related assets fixture")
                val web = requireNotNull(renderedPreview())
                instrumentation.runOnMainSync { assertFalse(web.settings.javaScriptEnabled) }
                // Wait for the image decoder as well as the initial document accessibility tree.
                find("Local fixture image")
                waitForColor(Color.rgb(22, 164, 184))
                waitForColor(Color.rgb(46, 179, 107))
                waitForColor(Color.rgb(193, 101, 33))
                assertTrue("An asset outside the selected directory changed the preview",
                    countColor(Color.rgb(249, 2, 154)) == 0)
            }
        } finally {
            if (StudioOfflinePreviewFixture.project(app) == project) {
                instrumentation.runOnMainSync { StudioOfflinePreviewFixture.forget(app, project) }
            }
            assertTrue(DocumentsContract.getDocumentId(project) != DocumentsContract.getTreeDocumentId(workspace))
            assertTrue(DocumentsContract.deleteDocument(app.contentResolver, project))
        }
    }

    @Test fun archivedHtmlCssAndSvgKeepTheirVersionWhenNamesMatch() {
        requireFixture()
        val id = UUID.randomUUID().toString().take(8)
        val name = "AAH related assets fixture $id"
        val uri = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:AAH-assets-$id")
        fun files(css: String, svg: String) = linkedMapOf(
            "scene/index.html" to """<!doctype html><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <link rel="stylesheet" href="palette.css"><h2>Archive related assets</h2><div id="color"></div>""",
            "scene/palette.css" to "#color{width:120px;height:48px;background:$css}",
            "scene/shape.svg" to """<svg xmlns="http://www.w3.org/2000/svg" width="140" height="60">
                <rect x="5" y="5" width="130" height="50" fill="$svg"/></svg>""",
        )
        StudioOfflinePreviewFixture.versionsWithFiles(app, uri, name, files("#bf642b", "#54a52c"),
            files("#136dae", "#c82c77")).use {
            withStudio(phone = true) {
                click(app.getString(R.string.studio_home_library))
                click(name)
                val allVersions = listOf(Color.rgb(19, 109, 174) to Color.rgb(200, 44, 119),
                    Color.rgb(191, 100, 43) to Color.rgb(84, 165, 44))
                allVersions.forEachIndexed { idx, (css, svg) ->
                    if (idx > 0) {
                        click("历史版本")
                        click(versionLabel(1))
                    }
                    click("预览")
                    find("Archive related assets")
                    waitForColor(css)
                    back()
                    click("scene/index.html")
                    click("scene/shape.svg")
                    click("预览")
                    find("文件预览")
                    waitForColor(svg)
                    back()
                }
            }
        }
    }

    private fun requireFixture() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioPreviewAssets") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp < 600)
        assumeTrue(StudioOfflinePreviewFixture.project(app) == null)
    }

    private fun versionLabel(number: Int): String {
        repeat(45) {
            current().firstNotNullOfOrNull { node -> node.text?.toString()?.takeIf { it.startsWith("版本 $number ") } }
                ?.let { return it }
            android.os.SystemClock.sleep(80)
        }
        error("Missing version $number.")
    }

    private fun renderedPreview(): WebView? {
        var rendered: WebView? = null
        fun find(view: View): WebView? = when {
            !view.isShown -> null
            view is WebView -> view
            view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
            else -> null
        }
        instrumentation.runOnMainSync { rendered = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull(::find) }
        return rendered
    }

    private fun waitForColor(expected: Int) {
        repeat(12) {
            if (countColor(expected) > 32) return
            android.os.SystemClock.sleep(120)
        }
        error("The rendered fixture didn't contain the expected color: $expected")
    }

    private fun countColor(expected: Int): Int {
        val bitmap = requireNotNull(ui.takeScreenshot())
        val image = if (bitmap.config == Bitmap.Config.HARDWARE) requireNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false)) else bitmap
        return try {
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            pixels.count { c -> abs(Color.red(c) - Color.red(expected)) <= 4 &&
                abs(Color.green(c) - Color.green(expected)) <= 4 && abs(Color.blue(c) - Color.blue(expected)) <= 4 }
        } finally {
            if (image !== bitmap) image.recycle()
            bitmap.recycle()
        }
    }

    private fun document(parent: Uri, mime: String, name: String): Uri =
        requireNotNull(DocumentsContract.createDocument(app.contentResolver, parent, mime, name))

    private fun write(parent: Uri, mime: String, name: String, bytes: ByteArray) {
        val uri = document(parent, mime, name)
        requireNotNull(app.contentResolver.openOutputStream(uri)).use { it.write(bytes) }
    }
}
