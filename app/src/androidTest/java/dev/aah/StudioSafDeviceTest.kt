package dev.aah

import dev.aah.lab.R

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/** Isolated emulator only. Intercept the picker: never browse user files, submit a task or grant access. */
@RunWith(AndroidJUnit4::class)
class StudioSafDeviceTest : StudioUiFixture() {
    @Test fun privateWorkspaceKeepsItsOriginalDocumentPicker() = withStudio {
        assumeTrue(args.getString("studioUiEmpty") == "true")
        tap(app.getString(R.string.studio_home_add_attachment))
        find(app.getString(R.string.studio_home_add_file))
        assertFalse(current().any { it.matches(app.getString(R.string.studio_home_add_text_zip)) })
        back()
        find(app.getString(R.string.studio_home_task_input))
    }

    /** Also run at 320 dp / 1.6x on a disposable open project with its existing tree grant. */
    @Test fun confirmCancelAndRemoveOneLocalTextSnapshot() = withStudio {
        assumeTrue(args.getString("studioUiBuiltProject") == "true")
        val inputs = File(app.cacheDir, "gradle-inputs").apply { mkdirs() }
        val folder = Files.createTempDirectory(inputs.toPath(), "studio-ui-").toFile()
        val file = folder.resolve("notes.txt").apply { writeText("测试附件\n".repeat(16_000)) }
        val source = FileProvider.getUriForFile(app, app.packageName + ".project-apks", file)
        val launches = mutableListOf<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
                launches += intent
                return if (launches.size == 1 && intent.action == Intent.ACTION_OPEN_DOCUMENT)
                    Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(source))
                else Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            tap(app.getString(R.string.studio_home_add_attachment))
            tap(app.getString(R.string.studio_home_add_text_zip))
            find("确认附件")
            find(file.name)
            val intent = launches.single()
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
            assertTrue(intent.hasCategory(Intent.CATEGORY_OPENABLE))
            assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
            val types = requireNotNull(intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES))
            assertTrue("application/zip" in types && "text/*" in types)
            assertEquals(listOf("image/svg+xml"), types.filter { it.startsWith("image/") })
            assertFalse(types.any { it.startsWith("video/") || it == "*/*" })
            scrollTo("确认添加")
            tap("确认添加")
            val label = "文本 · 已复制 · 仅本次"
            val details = target(label)
            assertFalse(Rect.intersects(details, target("移除文本或 ZIP")))
            assertTrue(file.delete()) // Never reopen the temporary source after confirmation.
            tap(label)
            find("本次附件")
            find("notes.txt")
            scrollTo("更换")
            click("更换")
            find(label)
            instrumentation.waitForIdleSync()
            assertEquals(2, launches.size)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, launches.last().action)
            tap(label)
            find("notes.txt")
            scrollTo("移除")
            tap("移除")
            find(app.getString(R.string.studio_home_task_input))
            assertFalse(current().any { it.matches(label) || it.matches("移除文本或 ZIP") })
        } finally {
            instrumentation.removeMonitor(monitor)
            folder.deleteRecursively()
        }
    }
}
