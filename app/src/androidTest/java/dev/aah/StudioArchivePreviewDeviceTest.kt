package dev.aah

import dev.aah.lab.R

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises just the local ZIP viewer on a disposable phone UI and an explicit SAF workspace. */
@RunWith(AndroidJUnit4::class)
class StudioArchivePreviewDeviceTest : StudioUiFixture() {
    @Test fun projectZipPaginatesDirectoriesAndShowsHtmlOnlyAsSource() {
        requireFixture()
        val workspace = requireNotNull(app.getSharedPreferences("android-project", Context.MODE_PRIVATE)
            .getString("workspace_tree", null)?.let(Uri::parse)) { "Select the disposable ZIP-test workspace first." }
        val name = "AAH-ZIP-" + UUID.randomUUID().toString().take(8)
        val project = ProjectRecoveryTools.createFixture(app, workspace, name, "dev.aah.zip.preview.fixture", name)
        try {
            val zip = requireNotNull(DocumentsContract.createDocument(app.contentResolver, project, "application/zip", ZIP_NAME))
            requireNotNull(app.contentResolver.openOutputStream(zip)).let(::writeZip)
            val original = requireNotNull(app.contentResolver.openInputStream(zip)).use { it.readBytes() }
            runBlocking {
                suspendCoroutineUninterceptedOrReturn<Unit> { StudioOfflinePreviewFixture.open(app, project, name, it) }
            }
            withStudio(phone = true) {
                click(app.getString(R.string.studio_home_projects))
                click(app.getString(R.string.studio_home_project_files))
                click(ZIP_NAME)
                find("ZIP 预览")
                find("根目录")
                click("pages")
                scrollTo("继续加载")
                click("继续加载")
                // Wait until the lazy list can scroll into the appended page.
                val down = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
                val deadline = SystemClock.uptimeMillis() + 12_000
                while (current().none { it.matches(HTML_NAME) || it.isScrollable && down in it.actionList }) {
                    check(SystemClock.uptimeMillis() < deadline) { "ZIP directory did not append the next page" }
                    SystemClock.sleep(80)
                }
                scrollTo(HTML_NAME)
                click(HTML_NAME)
                find("pages/$HTML_NAME")
                find("第 1 / 2 页")
                click("下一页")
                find("第 2 / 2 页")
                assertFalse("ZIP's HTML entry was passed to a renderer", visibleWebView())
                click("上一页")
                find("第 1 / 2 页")
                back()
                // This entry is on the second directory page. Do not scroll or load it again.
                find(HTML_NAME) { it.isVisibleToUser }
                back()
                find("根目录")
                back()
                find(ZIP_NAME)
                assertTrue("Preview changed the actual source archive",
                    requireNotNull(app.contentResolver.openInputStream(zip)).use { it.readBytes() }.contentEquals(original))
            }
        } finally {
            if (StudioOfflinePreviewFixture.project(app) == project) {
                instrumentation.runOnMainSync { StudioOfflinePreviewFixture.forget(app, project) }
            }
            assertTrue(DocumentsContract.getDocumentId(project) != DocumentsContract.getTreeDocumentId(workspace))
            assertTrue(DocumentsContract.deleteDocument(app.contentResolver, project))
        }
    }

    @Test fun noProjectLocalZipUsesTheSystemPickerAndCanCancelWithoutAttachingAnything() {
        requireFixture()
        withStudio(phone = true) {
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            val provider = picker.resolveActivity(app.packageManager)?.packageName
            click(app.getString(R.string.studio_home_tools))
            click(app.getString(R.string.studio_home_preview_zip))
            var owner: String? = null
            repeat(32) {
                if (owner == null) {
                    owner = ui.rootInActiveWindow?.packageName?.toString()
                        ?.takeIf { it != app.packageName && (it == provider || it.contains("documentsui", ignoreCase = true)) }
                    if (owner == null) SystemClock.sleep(100)
                }
            }
            assertTrue("Expected the system's document picker, got ${ui.rootInActiveWindow?.packageName}", owner != null)
            // DocumentsUI can reopen a nested directory. Back first navigates its parents.
            // Only dismiss the picker we observed, never a subsequent app window.
            var remaining = 8
            while (remaining-- > 0) {
                ui.waitForIdle(400, 5000)
                if (Build.VERSION.SDK_INT >= 34) ui.clearCache()
                val window = ui.rootInActiveWindow ?: break
                if (!window.refresh() || window.packageName?.toString() != owner) break
                back()
            }
            find(app.getString(R.string.studio_home_task_input))
            assertTrue(StudioOfflinePreviewFixture.project(app) == null)
            assertTrue(current().none { it.matches("ZIP 预览") || it.matches(ZIP_NAME) })
        }
    }

    private fun requireFixture() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioOfflineZip") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp < 600)
        assumeTrue("Use a disposable installation with no other selected project.", StudioOfflinePreviewFixture.project(app) == null)
    }

    private fun visibleWebView(): Boolean {
        var rendered = false
        fun contains(view: View): Boolean = view.isShown && (view is WebView || view is ViewGroup &&
            (0 until view.childCount).any { contains(view.getChildAt(it)) })
        instrumentation.runOnMainSync {
            rendered = WindowInspector.getGlobalWindowViews().any(::contains)
        }
        return rendered
    }

    private fun writeZip(output: OutputStream) {
        ZipOutputStream(output).use { archive ->
            fun add(path: String, content: String) {
                archive.putNextEntry(ZipEntry(path))
                archive.write(content.toByteArray(Charsets.UTF_8))
                archive.closeEntry()
            }
            for (i in 0 until 52) add("pages/note-${i.toString().padStart(2, '0')}.txt", "Fixture item $i.\n")
            add("pages/$HTML_NAME", "<!doctype html><h1>Displayed as text, not rendered</h1>\n" +
                "x".repeat(2300) + "\n<!-- final page fixture -->\n")
        }
    }

    private companion object {
        const val ZIP_NAME = "offline-preview-fixture.zip"
        const val HTML_NAME = "zz-source.html"
    }
}
