package dev.aah

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Bundle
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
import kotlin.math.abs
import kotlin.math.roundToInt

/** Synthetic, offline conversation on a fresh emulator. Refuse to overwrite real data. */
@RunWith(AndroidJUnit4::class)
class StudioMessageSaveDeviceTest : StudioUiFixture() {
    @Test fun bookmarkAndTemplateAreSeparateDestinationsForTheSameMessage() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioSaveFixture") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp in 320..599)
        val marks = app.getSharedPreferences("studio-message-bookmarks", Context.MODE_PRIVATE)
        val promptFile = File(app.noBackupFilesDir, "studio-prompts.json")
        check(marks.all.isEmpty() && !promptFile.exists()) { "Refusing to change existing bookmarks or prompts" }
        StudioPublicWorkRecordFixture.createMessageSelectionFixture(app)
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
            find(app.getString(R.string.studio_message_copy))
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
            // Save destinations is a dialog; the question's actions live in a separate popup.
            // Observe that popup before sending Back again, not merely an idle accessibility queue.
            find(app.getString(R.string.studio_message_edit)) { it.control()?.isClickable == true }
            back()
            find(app.getString(R.string.studio_home_task_input)) { it.control()?.isEditable == true }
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
            find(app.getString(R.string.studio_home_task_input))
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
        val copy = label("复制全文", "Copy full text")
        val save = label("保存", "Save")

        val composerLabel = label("任务指令", "Task instructions")
        val emptyHint = label("输入开发需求", "What would you like to build?")
        val removeLabel = label("移除引用", "Remove quote")
        val selectedReplyTitle = label("引用片段 · AAH", "Quoted selection · AAH")
        val wholeSelfTitle = label("引用 · 我", "Quote · Me")
        val selectedSelfTitle = label("引用片段 · 我", "Quoted selection · Me")
        withStudio(phone = true, composerDescription = composerLabel) {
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
            find(ISOLATED_REPLY) // A locale switch must not translate chat content.
            checkConversationFind(::label, ::shot)
            openMessage(ISOLATED_REPLY)
            for (action in listOf(copy, label("引用整条消息", "Quote whole message"), save, label("分享", "Share"))) find(action)
            assertFalse(current().any { it.matches(label("Copy full text", "复制全文")) ||
                it.matches(label("选择文本", "Select text")) || it.matches(label("重新编辑", "Edit again")) })
            shot("message-actions")
            back()

            val gesture = StudioSelectionGesture(instrumentation)
            val originalTasks = StudioPublicWorkRecordFixture.taskIdentitySnapshot(app)
            assertTrue("Missing the isolated seeded queue", originalTasks.isNotEmpty())
            val draft = "Existing offline draft, no send"
            fun editDraft(text: String) {
                val field = requireNotNull(find(composerLabel) { it.control()?.isEditable == true }.control())
                assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }))
            }
            editDraft(draft)
            find(draft)
            if (gesture.keyboardVisible(ISOLATED_REPLY)) back()
            // Do not compare against a guessed Android word boundary: actual drag handles decide it.
            val part = gesture.selectAndDrag(ISOLATED_REPLY)
            shot("native-selection")
            gesture.quoteThroughVisibleToolbar(label("引用所选文字", "Quote selection")) { shot("native-quote-toolbar") }
            find(selectedReplyTitle)
            find(part)
            shot("selection-draft")
            assertFalse(current().any { it.matches(copy) })
            find(draft)
            assertEquals(originalTasks, StudioPublicWorkRecordFixture.taskIdentitySnapshot(app))
            // Preserve the exact original English accessibility path. A successful
            // ACTION_CLICK must actually remove the quote; never retry via touch.
            // The Chinese case and remaining removals still exercise physical taps.
            removeQuote(composerLabel, removeLabel, selectedReplyTitle, viaAccessibility = !zh)
            find(draft)
            assertEquals(originalTasks, StudioPublicWorkRecordFixture.taskIdentitySnapshot(app))
            find(ISOLATED_REPLY) // The source was neither edited nor sent.
            shot("selection-removed")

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
            find(label("重新编辑", "Edit again"))
            click(label("引用整条消息", "Quote whole message"))
            find(wholeSelfTitle)
            removeQuote(composerLabel, removeLabel, wholeSelfTitle)
            find(draft)
            if (gesture.keyboardVisible(ISOLATED)) back()
            scrollTo(ISOLATED)
            val userPart = gesture.selectAndDrag(ISOLATED)
            gesture.quoteThroughAccessibility(ISOLATED)
            find(selectedSelfTitle)
            find(userPart)
            find(draft)
            removeQuote(composerLabel, removeLabel, selectedSelfTitle)
            find(draft)
            assertEquals(originalTasks, StudioPublicWorkRecordFixture.taskIdentitySnapshot(app))
            // The locale runner exercises both languages sequentially on the same guarded fixture.
            editDraft("")
            find(emptyHint)

            // A genuinely short (<100 characters), six-line question is rendered with a five-line
            // bubble limit. Native Select all can still address the invisible backing characters.
            val clippedPrompt = StudioPublicWorkRecordFixture.CLIPPED_PROMPT
            check(clippedPrompt.length < 100 && clippedPrompt.lines().size > 5)
            if (gesture.keyboardVisible(ISOLATED)) back()
            click(label("历史对话", "Conversation history"))
            click(StudioPublicWorkRecordFixture.CLIPPED_TITLE)
            val full = label("查看完整指令", "View full prompt")
            find(full)
            editDraft(draft)
            find(draft)
            if (gesture.keyboardVisible(clippedPrompt)) back()
            val selectAll = app.getString(android.R.string.selectAll) // system's actual native menu label
            val clippedTitle = label("选区包含折叠内容", "Selection includes hidden text")
            val clippedHint = label("请先查看完整指令，再选择需要引用的文字。当前草稿和引用保持不变。",
                "Open the full prompt and select the text again. Your draft and quote are unchanged.")
            gesture.assertFixedClippedPreview(clippedPrompt)
            gesture.selectAllByTouch(clippedPrompt, selectAll)
            gesture.assertFixedClippedPreview(clippedPrompt)
            gesture.quoteThroughVisibleToolbar(label("引用所选文字", "Quote selection")) {}
            find(clippedTitle)
            find(clippedHint)
            shot("clipped-selection-feedback")
            click(label("取消", "Cancel"))
            find(draft)
            awaitQuoteRemoved(composerLabel, removeLabel)
            assertEquals(originalTasks, StudioPublicWorkRecordFixture.taskIdentitySnapshot(app))

            // Accessibility follows the same rejection path. Opening the full reader is explicit;
            // neither rejecting the selection nor opening the full reader implicitly stages a quote.
            gesture.assertFixedClippedPreview(clippedPrompt)
            gesture.selectAllByTouch(clippedPrompt, selectAll)
            gesture.assertFixedClippedPreview(clippedPrompt)
            gesture.quoteThroughAccessibility(clippedPrompt)
            find(clippedTitle)
            click(full)
            find(label("任务指令", "Task prompt"))
            find(clippedPrompt)
            click(label("关闭", "Close"))
            find(draft)
            awaitQuoteRemoved(composerLabel, removeLabel)
            assertEquals(originalTasks, StudioPublicWorkRecordFixture.taskIdentitySnapshot(app))
            editDraft("")
            find(emptyHint)
        }
    }

    /** Reuse the seeded conversation; this only opens, searches and closes it. */
    @Test fun conversationFindUsesTheAvailableDialogWidth() {
        assumeTrue(args.getString("studioSaveFixture") == "true" && args.containsKey("studioFindContentDp"))
        val requested = requireNotNull(args.getString("studioFindContentDp")).toInt()
        val tag = requireNotNull(args.getString("studioSurfaceLocale"))
        assertEquals(tag, app.resources.configuration.locales[0].toLanguageTag())
        fun label(zh: String, en: String) = if (tag == "zh-CN") zh else en
        withStudio(phone = true) {
            click(app.getString(R.string.studio_chat_history))
            click(ISOLATED)
            find(ISOLATED_REPLY)
            checkConversationFind(::label, { capture("find-${requested}dp") }, requested)
        }
    }

    private fun checkConversationFind(
        label: (String, String) -> String, shot: (String) -> Unit, expectedContentDp: Int? = null,
    ) {
        val title = label("搜索当前对话", "Search this chat")
        val input = label("输入关键词", "Search text")
        val empty = label("搜索这段对话中的提问和 AAH 回复", "Search your questions and AAH replies in this chat")
        val first = label("第 1 处，共 2 处", "Match 1 of 2")
        val previous = label("上一处", "Previous match")
        val next = label("下一处", "Next match")
        fun enter(query: String) {
            val field = requireNotNull(find(input) { it.control()?.isEditable == true }.control())
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
            }))
        }

        click(title)
        find(empty)
        find(title)
        enter("absent-in-this-fixture")
        find(label("当前对话中没有匹配的内容", "No matches in this chat"))
        // With no matches, both layouts give the *whole dialog content* to this field.
        // Measure after frame padding and safe insets, with the same nonempty-field decoration.
        val available = settledBounds("absent-in-this-fixture") { it.isEditable && it.isEnabled }
        if (expectedContentDp != null) {
            assertEquals("Boundary fixture did not reach the intended content width",
                (expectedContentDp * app.resources.displayMetrics.density).roundToInt(), available.width())
        }
        click(label("清空搜索", "Clear search"))
        find(empty)

        enter("独立")
        find(first)
        find(label("我的提问", "Your question"))
        find(ISOLATED)
        val field = settledBounds("独立") { it.isEditable && it.isEnabled }
        assertFindLayout(available, field, settledBounds(previous) { it.isEnabled }, settledBounds(next) { it.isEnabled })
        click(previous)
        find(label("第 2 处，共 2 处", "Match 2 of 2"))
        find(label("AAH 回复", "AAH reply"))
        find(ISOLATED_REPLY)
        shot("conversation-find")
        click(next)
        find(first)
        find(label("我的提问", "Your question"))
        click(label("关闭", "Close"))
        find(ISOLATED_REPLY)
    }

    private fun assertFindLayout(available: Rect, field: Rect, previous: Rect, next: Rect) {
        val density = app.resources.displayMetrics.density
        val inline = available.width() / density >= 560f
        val expectedWidth = available.width() - if (inline) (220 * density).roundToInt() else 0
        val bounds = "available=$available field=$field previous=$previous next=$next density=$density"
        assertTrue("Wrong search-field width (expected $expectedWidth px): $bounds",
            abs(field.width() - expectedWidth) <= 1)
        assertTrue("Controls extend beyond the dialog: $bounds", listOf(field, previous, next).all {
            it.left >= available.left - 1 && it.right <= available.right + 1
        })
        assertTrue("Navigation buttons must share a row without overlapping: $bounds",
            (previous.right <= next.left || next.right <= previous.left) &&
                minOf(previous.bottom, next.bottom) > maxOf(previous.top, next.top))
        if (inline) {
            val buttons = listOf(previous, next)
            assertTrue("Wide dialog must place navigation beside the field: $bounds",
                buttons.all { it.centerY() in field.top until field.bottom } &&
                    ((abs(field.left - available.left) <= 1 && buttons.all { it.left >= field.right }) ||
                     (abs(field.right - available.right) <= 1 && buttons.all { it.right <= field.left })))
        } else {
            assertTrue("Narrow dialog must place navigation below the full-width field: $bounds",
                previous.top >= field.bottom && next.top >= field.bottom)
        }
    }

    private fun openMessage(text: String) {
        val label = app.getString(if (text == ISOLATED) R.string.studio_message_more_self else R.string.studio_message_more_reply)
        scrollTo(label)
        tap(label) // 48dp pointer target; not a long press on the bubble or a synthetic menu callback.
        find(app.getString(R.string.studio_message_copy))
    }
}
