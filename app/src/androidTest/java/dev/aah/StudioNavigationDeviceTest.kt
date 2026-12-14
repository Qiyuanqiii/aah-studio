package dev.aah

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files

/** Opt in on an idle, isolated emulator. No settings are saved and no provider calls are made. */
@RunWith(AndroidJUnit4::class)
class StudioNavigationDeviceTest {
    private val args = InstrumentationRegistry.getArguments()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val ui by lazy { instrumentation.uiAutomation }

    private fun withStudio(phone: Boolean = false, block: () -> Unit) {
        assumeTrue(args.getString("studioUi") == "true")
        if (phone) assumeTrue(app.resources.configuration.screenWidthDp < 600)
        val activity = instrumentation.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            find("任务指令")
            block()
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun nodes(root: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> = buildList {
        if (root == null) return@buildList
        if (root.isVisibleToUser) add(root)
        for (i in 0 until root.childCount) addAll(nodes(root.getChild(i)))
    }

    private fun current() = nodes(ui.rootInActiveWindow).filter { it.packageName == app.packageName }
    private fun AccessibilityNodeInfo.matches(label: String) = text?.toString() == label || contentDescription?.toString() == label

    private fun find(label: String, ready: (AccessibilityNodeInfo) -> Boolean = { true }): AccessibilityNodeInfo {
        val timeout = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < timeout) {
            current().lastOrNull { it.matches(label) && ready(it) }?.let { return it }
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label")
    }

    private fun click(label: String) {
        fun target(node: AccessibilityNodeInfo) = generateSequence(node) { it.parent }
            .firstOrNull { it.isClickable && it.isEnabled }
        val node = find(label) { target(it) != null }
        assertTrue("Could not click $label", target(node)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        ui.waitForIdle(180, 5000)
    }

    private fun back() {
        assertTrue(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        ui.waitForIdle(180, 5000)
    }

    private fun capturePrompt(name: String) {
        if (args.getString("studioUiShots") != "true") return
        ui.waitForIdle(300, 5000)
        val image = requireNotNull(ui.takeScreenshot())
        try {
            app.cacheDir.resolve("studio-ui-$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    @Test fun singleComposerKeepsDraftAcrossDestinations() = withStudio(phone = true) {
        val input = current().single { it.isEditable && !it.isPassword }
        val draft = "Studio navigation fixture"
        assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, draft)
        }))
        find(draft)
        click("工程")
        find("私有工作区")
        click("任务")
        find("预算")
        val firstUse = args.getString("studioUiEmpty") == "true"
        if (firstUse) {
            click("输入任务")
            find(draft) { it.isFocused }
            if (current().none { it.matches("作品") }) back()
        }
        click("作品")
        if (firstUse) {
            find("暂无作品")
            find("新建工程")
        }
        find("作品") { generateSequence(it) { node -> node.parent }.any { node -> node.isSelected } }
        click("对话")
        find(draft)
        assertEquals(1, current().count { it.isEditable })
        click("添加附件")
        find("添加文件")
        find("添加 SQLite 数据库")
        find("Shizuku 文件")
        assertFalse(current().any { it.matches("构建 APK") || it.matches("无障碍设置") })
        back()
        find(draft)
        click("新对话")
        click("恢复草稿")
        find(draft)
    }

    @Test fun settingsSubpagesReturnToTheSameForm() = withStudio(phone = true) {
        click("设置")
        find("API Key")
        click("模型与连接")
        find("Base URL")
        back()
        click("工具审批")
        find("完全权限")
        click("返回")
        click("联网与 MCP")
        find("MCP 端点")
        back()
        find("API Key")
        click("关闭")
        find("任务指令")
    }

    @Test fun backgroundProgressStaysOutOfTheDisplayedConversation() = withStudio(phone = true) {
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "studio-active-").toFile()
        val goal = "Background fixture goal"
        try {
            // A completed local build supplies a real, unrelated displayed turn for this run.
            if (args.getString("studioUiBuiltProject") == "true") find("已完成")
            StudioPromptFixture.background(app, directory.resolve("turn.json"), goal).use {
                click("设置")
                find("任务结束后可更改模型。")
                click("关闭")
                find("任务指令")
                assertFalse(current().any { it.matches(goal) || it.matches("取消任务") })
            }
            click("设置")
            find("保存模型")
            click("关闭")
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun promptOverSettingsSavesTheChoiceAndPlanWithoutClosingTheForm() = withStudio {
        if (current().any { it.matches("打开导航") }) click("打开导航")
        click("设置")
        find("API Key")
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "studio-prompt-").toFile()
        try {
            val tools = StudioPromptFixture.tools(app, directory.resolve("turn.json")).associateBy { it.name }
            runBlocking {
                withTimeout(30_000) {
                    val question = async(Dispatchers.Default) {
                        tools.getValue("ask_user_question").execute(Json.parseToJsonElement("""
                            {"question":"计数器启动时从哪里开始？","choices":[
                              {"label":"上次读数","description":"保留上次关闭时的数值。"},
                              {"label":"从零开始"}]}
                        """).jsonObject)
                    }
                    click("从零开始")
                    capturePrompt("question")
                    click("提交回答")
                    val reply = Json.parseToJsonElement(question.await()).jsonObject
                    assertEquals("从零开始", reply.getValue("answer").jsonObject.getValue("text").jsonPrimitive.content)
                    find("API Key")
                    val plan = async(Dispatchers.Default) {
                        tools.getValue("request_plan_review").execute(Json.parseToJsonElement("""
                            {"summary":"让计数器每次启动时归零。","steps":["修改初始值","运行计数测试","构建调试 APK"]}
                        """).jsonObject)
                    }
                    find("审批计划")
                    capturePrompt("plan")
                    click("批准并继续")
                    assertEquals("approved", Json.parseToJsonElement(plan.await()).jsonObject.getValue("status").jsonPrimitive.content)
                }
            }
            find("API Key")
            click("关闭")
            find("任务指令")
        } finally {
            directory.deleteRecursively()
        }
    }
}
