package dev.aah

import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.LocaleManagerCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.R
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StudioEditorDraftDeviceTest : StudioUiFixture() {
    private fun field(label: String, window: Int) = requireNotNull(find(label) { node ->
        node.windowId == window && node.control()?.let { it.isEditable && it.isEnabled } == true
    }.control())

    private fun edit(window: Int, label: String, value: String) {
        assertTrue(field(label, window).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }))
        field(value, window)
    }

    @Test fun newKotlinDraftSurvivesRecreationUntilDiscarded() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioUiEmpty") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp < 600)
        val tags = listOfNotNull(
            app.getSharedPreferences("studio-ui-language", Context.MODE_PRIVATE).all["choice"] as? String,
            LocaleManagerCompat.getApplicationLocales(app).toLanguageTags(),
            LocaleManagerCompat.getSystemLocales(app).toLanguageTags(),
        ).filter { it.isNotEmpty() }.joinToString(",")
        val labels = StudioUiLocaleFixture.follow(app, tags)
        val composer = labels.getString(R.string.studio_home_task_input)
        val prefix = "src/main/kotlin/"
        val name = "Draft" + UUID.randomUUID().toString().replace("-", "")
        val path = "$prefix$name.kt"
        val body = "class $name"
        fun newFile(): Int {
            find(composer)
            click(labels.getString(R.string.studio_home_tools))
            click(labels.getString(R.string.studio_home_workspace_files))
            click("新建 Kotlin")
            return find("新建文件").windowId
        }

        instrumentation.setInTouchMode(true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var original: MainActivity
            scenario.onActivity { original = it }
            val editor = newFile()
            edit(editor, prefix, path)
            edit(editor, "文件内容", body)

            scenario.recreate()
            scenario.onActivity { assertNotSame(original, it) }
            // The old dialog's accessibility nodes can outlive its Activity for a frame.
            val restored = find("新建文件") { it.windowId != editor }.windowId
            field(path, restored)
            field(body, restored)
            click("关闭")
            find("放弃未保存的编辑？")
            find(path)
            click("放弃改动")

            val fresh = newFile()
            field(prefix, fresh)
            assertTrue(field("文件内容", fresh).text.isNullOrEmpty())
            click("关闭")
            find(composer)
            assertFalse(File(app.filesDir, "workspace/$path").exists())
        }
    }
}
