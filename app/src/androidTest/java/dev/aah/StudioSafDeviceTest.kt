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
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import android.os.SystemClock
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
            val label = app.getString(R.string.studio_home_saf_text)
            val details = target(label)
            assertFalse(Rect.intersects(details, target(app.getString(R.string.studio_home_saf_remove))))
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
            assertFalse(current().any { it.matches(label) || it.matches(app.getString(R.string.studio_home_saf_remove)) })
        } finally {
            instrumentation.removeMonitor(monitor)
            folder.deleteRecursively()
        }
    }

    /** CI uses synthetic snapshot bytes and the exact real composer, never a third-party picker. */
    @Test fun selectedExpiredAndRemoveLabelsFollowTheUiLanguage() {
        assumeTrue(args.getString("studioHomeChrome") == "true")
        check(args.getString("studioUi") == "true")
        check(app.resources.configuration.screenWidthDp in 320..599)
        val tag = args.getString("studioHomeTag")
        check(tag == "en-US" || tag == "zh-CN")
        val english = tag == "en-US"
        val code = if (english) "en" else "zh"
        assertEquals(code, app.resources.configuration.locales[0].language)
        val chinese = listOf("文本 · 已复制 · 仅本次", "ZIP · 已复制 · 仅本次", "附件已失效 · 重新选择", "移除文本或 ZIP")
        val en = listOf("Text · Copied · This turn only", "ZIP · Copied · This turn only",
            "Attachment expired · Reselect", "Remove text or ZIP")
        val labels = if (english) en else chinese
        val opposite = if (english) chinese else en
        withStudio(phone = true) {
            lateinit var fixture: StudioSafChromeFixture
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().single()
                fixture = StudioSafChromeFixture(activity)
            }
            try {
                for ((index, actualName) in listOf(0 to "真实文本.txt", 1 to "已选文件")) {
                    val file = fixture.snapshot(actualName, index == 1)
                    instrumentation.runOnMainSync { fixture.select(file) }
                    find(labels[index]) { node ->
                        generateSequence(node) { it.parent }.any { it.stateDescription?.toString() == actualName }
                    }
                    assertFalse(Rect.intersects(target(labels[index]), target(labels[3])))
                    assertFalse(current().any { node -> opposite.any { node.matches(it) } })
                    capture("home-saf-${if (index == 0) "text" else "zip"}-$code")
                    click(labels[3])
                    awaitRemoved(labels[index], labels[3])
                    instrumentation.runOnMainSync { fixture.assertRemoved() }
                }
                // Simulate the safe, bytes-free state produced when only the presence flag is restored.
                instrumentation.runOnMainSync { fixture.restoreMissingMarker() }
                find(labels[2])
                assertFalse(Rect.intersects(target(labels[2]), target(labels[3])))
                assertFalse(current().any { node -> opposite.any { node.matches(it) } })
                capture("home-saf-expired-$code")
                click(labels[3])
                awaitRemoved(labels[2], labels[3])
                instrumentation.runOnMainSync { fixture.assertRemoved() }
            } finally {
                instrumentation.runOnMainSync { fixture.close() }
            }
        }
    }

    private fun awaitRemoved(label: String, remove: String) {
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (current().none { it.matches(label) || it.matches(remove) }) return
            SystemClock.sleep(80)
        }
        error("Removed attachment chip still reachable")
    }
}
