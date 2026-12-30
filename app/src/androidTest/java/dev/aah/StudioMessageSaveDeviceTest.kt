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
            click("历史对话")
            click(ISOLATED)
            find(ISOLATED_REPLY)
            click(app.getString(R.string.studio_home_add_attachment))
            find(app.getString(R.string.studio_home_bookmarks))
            find(app.getString(R.string.studio_home_prompts))
            back()
            find(ISOLATED_REPLY)
            openMessage(ISOLATED_REPLY)
            assertFalse(current().any { it.matches(mark) || it.matches(template) || it.matches("收藏回复") || it.matches("添加书签") })
            capture("message-actions-save")
            click(save)
            find(mark)
            find(template)
            capture("message-save-choices")
            back()
            find("复制全文")
            assertTrue(bookmarkRefs().isEmpty())
            assertEquals(old, promptFile.readText())
            click(save)
            click(mark)
            find(app.getString(R.string.studio_home_task_input))
            val marked = bookmarkRefs().single()
            assertTrue(marked.startsWith("a:"))
            assertEquals(old, promptFile.readText())

            // The question shares the same turn, but its original-location reference is distinct.
            openMessage(ISOLATED)
            click(save)
            find(mark)
            assertFalse(current().any { it.matches(unmark) })
            back()
            click("关闭消息操作")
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
            find(app.getString(R.string.studio_home_task_input))
            val saved = promptFile.readText()
            val prompts = JSONArray(saved)
            assertEquals(2, prompts.length())
            assertEquals(ISOLATED_REPLY, prompts.getJSONObject(0).getString("body"))
            assertEquals("AAH 回复", prompts.getJSONObject(0).getString("category"))
            assertEquals("fixture-old", prompts.getJSONObject(1).getString("id"))
            assertEquals("Keep this", prompts.getJSONObject(1).getString("body"))
            assertEquals(listOf(marked), bookmarkRefs())
        }
        withStudio(phone = true) {
            click("历史对话")
            click(ISOLATED)
            openMessage(ISOLATED_REPLY)
            click(save)
            val saved = promptFile.readText()
            click(unmark)
            find(app.getString(R.string.studio_home_task_input))
            assertTrue(bookmarkRefs().isEmpty())
            assertEquals(saved, promptFile.readText())
            find(ISOLATED_REPLY)
        }
    }

    private fun openMessage(text: String) {
        fun target(node: AccessibilityNodeInfo) = generateSequence(node) { it.parent }
            .firstOrNull { it.isEnabled && it.isLongClickable && !it.isEditable }
        scrollTo(text)
        val node = find(text) { target(it) != null }
        assertTrue("Long-press failed: $text", target(node)?.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) == true)
        find("复制全文")
    }
}
