package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        }
    }
}
