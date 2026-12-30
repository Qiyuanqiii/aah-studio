package dev.aah

import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Read-only navigation on the previously seeded fresh CI phone; neither sends a draft nor requests a permission. */
@RunWith(AndroidJUnit4::class)
class StudioHomeChromeDeviceTest : StudioUiFixture() {
    @Test fun chatAndAttachmentMenuUseOneLanguage() {
        assumeTrue(args.getString("studioHomeChrome") == "true")
        check(args.getString("studioUi") == "true")
        check(app.resources.configuration.screenWidthDp in 320..599)
        val tag = args.getString("studioHomeTag")
        check(tag == "en-US" || tag == "zh-CN")
        val english = tag == "en-US"
        val code = if (english) "en" else "zh"
        assertEquals(code, app.resources.configuration.locales[0].language)
        val englishTabs = listOf("Chat", "Projects", "Tasks", "Library")
        val chineseTabs = listOf("对话", "工程", "任务", "作品")
        val menuEn = listOf("Add file", "Add SQLite database", "Shizuku files", "Prompt library")
        val menuZh = listOf("添加文件", "添加 SQLite 数据库", "Shizuku 文件", "提示词收藏夹")
        val hint = if (english) "What would you like to build?" else "输入开发需求"
        val workspace = if (english) "Private workspace" else "私有工作区"
        withStudio(phone = true, composerDescription = if (english) "Task instructions" else "任务指令") {
            // Start from a new chat, independent of which synthetic history row was selected last.
            val newChat = if (english) "New chat" else "新对话"
            if (current().any { it.matches(newChat) }) click(newChat)
            // A new chat can focus the input automatically. Hide the IME before asserting the bottom bar.
            find(hint)
            val activeTabs = if (english) englishTabs else chineseTabs
            if (current().none { it.matches(activeTabs.last()) }) back()
            find(workspace)
            for (label in activeTabs) find(label)
            for (opposite in if (english) chineseTabs else englishTabs) {
                assertFalse("Unexpected other-language tab: $opposite", current().any { it.matches(opposite) })
            }
            find(hint)
            find(if (english) "New project" else "新建工程")
            find(if (english) "Open project" else "打开工程")
            find(if (english) "No model usage yet" else "暂无模型用量")
            capture("home-chrome-$code")
            click(if (english) "Add attachment" else "添加附件")
            for (label in if (english) menuEn else menuZh) find(label)
            for (opposite in if (english) menuZh else menuEn) {
                assertFalse("Unexpected other-language menu item: $opposite", current().any { it.matches(opposite) })
            }
            capture("home-add-$code")
            back()
            find(hint)
            val draft = "明天继续完善这个页面；原样保留这段中文。"
            val editorLabel = if (english) "Task instructions" else "任务指令"
            val editor = requireNotNull(find(editorLabel) { it.control()?.isEditable == true }.control())
            assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, draft)
            }))
            find(draft)
            click(if (english) "Add attachment" else "添加附件")
            click(if (english) "Clear draft" else "清空草稿")
            find(if (english) "Draft cleared" else "已清空草稿")
            assertFalse(current().any { it.matches(draft) })
            val undo = if (english) "Undo" else "撤销"
            capture("home-clear-$code")
            click(undo)
            find(draft)
            clearComposerDraft()
        }
    }

    @Test fun wideRecentChatsAndHistoryShowTheSameDraftBadge() {
        assumeTrue(args.getString("studioHomeChrome") == "true")
        check(args.getString("studioUi") == "true")
        check(app.resources.configuration.screenWidthDp >= 940)
        check(app.resources.configuration.locales[0].language == "en")
        StudioHomeDraftFixture.seed(app).use {
            withStudio {
                awaitDraftBadge()
                capture("home-wide-draft")
                // The history icon is localized by the separate message-action PR.
                // Here only the draft badge itself is under test.
                val history = current().firstOrNull { it.matches("Conversation history") || it.matches("历史对话") }
                    ?: error("Conversation history entry missing")
                click(history.contentDescription?.toString() ?: requireNotNull(history.text).toString())
                find("本机对话")
                awaitDraftBadge()
                capture("home-wide-history-draft")
            }
        }
    }

    private fun awaitDraftBadge() {
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            val labels = current().flatMap { listOfNotNull(it.text?.toString(), it.contentDescription?.toString()) }
            if (labels.any { Regex("(^|[,，\\s])Draft($|[,，\\s])").containsMatchIn(it) }) {
                // Do not confuse the badge with the synthetic user text (which contains no 草稿).
                assertFalse(labels.any { Regex("(^|[,，\\s])草稿($|[,，\\s])").containsMatchIn(it) })
                return
            }
            SystemClock.sleep(80)
        }
        error("Missing English Draft badge")
    }
}
