package dev.aah

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.StudioPublicWorkRecordFixture.ISOLATED
import dev.aah.StudioPublicWorkRecordFixture.ISOLATED_REPLY
import dev.aah.lab.R
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Synthetic, offline conversation on a fresh emulator. Refuse to overwrite real data. */
@RunWith(AndroidJUnit4::class)
class StudioMessageSaveDeviceTest : StudioUiFixture() {
    @Test fun bookmarkAndTemplateAreSeparateDestinationsForTheSameMessage() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioSaveFixture") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp in 320..599)
        val marks = app.getSharedPreferences("studio-message-bookmarks", Context.MODE_PRIVATE)
        val promptFile = File(app.noBackupFilesDir, "studio-prompts.json")
        check(marks.all.isEmpty() && !promptFile.exists()) { "Refusing to change existing bookmarks or prompts" }
        StudioPublicWorkRecordFixture.createChronicle(app)
        val old = """[{"id":"fixture-old","title":"Existing","category":"demo","body":"Keep this","starred":false}]"""
        check(promptFile.createNewFile())
        promptFile.writeText(old)
        val save = app.getString(R.string.studio_message_save)
        val mark = app.getString(R.string.studio_message_mark)
        val unmark = app.getString(R.string.studio_message_unmark)
        val template = app.getString(R.string.studio_message_as_template)
        fun bookmarkRefs() = marks.all.values.flatMap { (it as Set<*>).filterIsInstance<String>() }
        withStudio(phone = true) {
            click(app.getString(R.string.studio_chat_history))
            click(ISOLATED)
            find(ISOLATED_REPLY)
            openMessage(ISOLATED_REPLY)
            assertFalse(current().any { it.matches(mark) || it.matches(template) || it.matches("收藏回复") || it.matches("添加书签") })
            capture("message-actions-save")
            click(save)
            find(mark)
            find(template)
            capture("message-save-choices")
            back()
            find(app.getString(R.string.studio_message_copy))
            assertTrue(bookmarkRefs().isEmpty())
            assertEquals(old, promptFile.readText())
            click(save)
            click(mark)
            find("任务指令")
            val marked = bookmarkRefs().single()
            assertTrue(marked.startsWith("a:"))
            assertEquals(old, promptFile.readText())

            // The question shares the same turn, but its original-location reference is distinct.
            openMessage(ISOLATED)
            click(save)
            find(mark)
            assertFalse(current().any { it.matches(unmark) })
            back()
            click(app.getString(R.string.studio_message_actions_close))
            openMessage(ISOLATED_REPLY)
            click(save)
            find(unmark)
            click(template)
            find(app.getString(R.string.studio_message_template_editor))
            back()
            find(unmark)
            assertEquals(old, promptFile.readText())
            click(template)
            find(app.getString(R.string.studio_message_template_editor))
            scrollTo(save)
            click(save)
            find("任务指令")
            val saved = promptFile.readText()
            val prompts = JSONArray(saved)
            assertEquals(2, prompts.length())
            assertEquals(ISOLATED_REPLY, prompts.getJSONObject(0).getString("body"))
            assertEquals(app.getString(R.string.studio_template_reply_category), prompts.getJSONObject(0).getString("category"))
            assertEquals("fixture-old", prompts.getJSONObject(1).getString("id"))
            assertEquals("Keep this", prompts.getJSONObject(1).getString("body"))
            assertEquals(listOf(marked), bookmarkRefs())
        }
        withStudio(phone = true) {
            click(app.getString(R.string.studio_chat_history))
            click(ISOLATED)
            openMessage(ISOLATED_REPLY)
            click(save)
            val saved = promptFile.readText()
            click(unmark)
            find("任务指令")
            assertTrue(bookmarkRefs().isEmpty())
            assertEquals(saved, promptFile.readText())
            find(ISOLATED_REPLY)
        }
    }

    /** Runs after the guarded offline seeder, in a separate instrumentation invocation for each language. */
    @Test fun localizedSurfacesKeepOriginalMessageText() {
        assumeTrue(args.getString("studioSaveFixture") == "true")
        val tag = requireNotNull(args.getString("studioSurfaceLocale"))
        check(tag == "zh-CN" || tag == "en-US")
        assertEquals(tag, app.resources.configuration.locales[0].toLanguageTag())
        val zh = tag == "zh-CN"
        fun label(chinese: String, english: String) = if (zh) chinese else english
        fun shot(feature: String) = capture("locale-${if (zh) "zh" else "en"}-$feature")
        val close = label("关闭消息操作", "Close message actions")
        val copy = label("复制全文", "Copy full text")
        val select = label("选择文本", "Select text")
        val save = label("保存", "Save")

        withStudio(phone = true) {
            if (current().any { it.matches(label("打开导航", "Open navigation")) }) click(label("打开导航", "Open navigation"))
            click(label("设置", "Settings"))
            val appearance = label("主题", "Appearance")
            scrollTo(appearance)
            click(appearance)
            for (theme in listOf(label("原生", "Native"), label("浅色", "Light"), label("深色", "Dark"),
                    label("雾透", "Frosted glass"), label("速写本", "Sketchbook"))) {
                find(theme) { it.radioControl() != null }
            }
            find(label("使用系统壁纸", "Use system wallpaper"))
            assertFalse(current().any { it.matches(label("Native", "原生")) })
            shot("appearance")
            scrollTo(label("工作区壁纸", "Workspace wallpaper"))
            click(app.getString(R.string.studio_settings_close))

            click(label("历史对话", "Conversation history"))
            click(ISOLATED)
            openMessage(ISOLATED_REPLY)
            find("AAH")
            find(ISOLATED_REPLY) // The Chinese source body is intentionally unchanged under English.
            for (action in listOf(copy, select, label("引用回复", "Quote reply"), save, label("分享", "Share"), close)) find(action)
            assertFalse(current().any { it.matches(label("Copy full text", "复制全文")) })
            shot("message-actions")
            click(select)
            find(select)
            find(ISOLATED_REPLY)
            click(label("关闭", "Close"))

            openMessage(ISOLATED_REPLY)
            click(save)
            find(label("标记原文", "Bookmark original"))
            val asTemplate = label("存为模板", "Save as template")
            find(asTemplate)
            shot("save-destinations")
            click(asTemplate)
            find(label("存为提示词模板", "Save as prompt template"))
            find(label("分类（选填）", "Category (optional)"))
            find(label("添加变量", "Add variable"))
            find(label("提示词内容", "Prompt text"))
            click(label("关闭", "Close"))

            openMessage(ISOLATED)
            find(label("我", "Me"))
            find(label("重新编辑", "Edit again"))
            find(ISOLATED)
            click(close)
        }
    }

    private fun openMessage(text: String) {
        fun target(node: AccessibilityNodeInfo) = generateSequence(node) { it.parent }
            .firstOrNull { it.isEnabled && it.isLongClickable && !it.isEditable }
        scrollTo(text)
        val node = find(text) { target(it) != null }
        assertTrue("Long-press failed: $text", target(node)?.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) == true)
        find(app.getString(R.string.studio_message_copy))
    }
}
