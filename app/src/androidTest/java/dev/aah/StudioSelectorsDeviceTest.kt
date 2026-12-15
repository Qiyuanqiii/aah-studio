package dev.aah

import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.BuildConfig
import java.nio.file.Files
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
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated emulator only. Never save settings, grant permissions or call a model. */
@RunWith(AndroidJUnit4::class)
class StudioSelectorsDeviceTest : StudioUiFixture() {
    private fun openSettings() {
        if (current().any { it.matches("打开导航") }) click("打开导航")
        click("设置")
        find("API Key")
    }

    private fun activate(label: String) {
        scrollTo(label)
        click(label)
    }

    @Test fun localPlanEntryFollowsTheBuildFlagAndLeavesThemeSettingsReachable() = withStudio {
        openSettings()
        val plan = "ChatGPT 方案"
        if (BuildConfig.LOCAL_CHATGPT) {
            activate(plan)
            scrollTo("管理 ChatGPT 用量")
            click("返回")
            find("API Key")
        } else {
            assertFalse(current().any { it.matches(plan) })
        }
        activate("主题")
        scrollTo("原生")
        click("返回")
        scrollTo("API Key")
        click("关闭")
        find("任务指令")
    }

    @Test fun modelChoicesAreExclusiveAndCancellingApprovalRestoresTheSavedMode() = withStudio {
        openSettings()
        activate("模型与连接")
        // Selected radios need not expose ACTION_CLICK to accessibility services.
        if (radio("低").chosen()) selectRadio("高")
        selectRadio("低")
        selectRadio("最高")
        if (args.getString("studioUiEmpty") == "true") capture("reasoning")
        assertFalse(radio("低").chosen())
        click("返回")
        activate("工具审批")
        val preferences = app.getSharedPreferences("studio-approval", Context.MODE_PRIVATE)
        val before = preferences.getString("mode", null)
        val alternative = if (before == "FULL") "自动审批" else "完全权限"
        selectRadio(alternative)
        scrollTo(if (before == "FULL") "保存" else "启用完全权限")
        capture("approval-draft")
        activate("取消")
        activate("工具审批")
        assertFalse(radio(alternative).chosen())
        assertEquals(before, preferences.getString("mode", null))
        click("返回")
        click("关闭")
    }

    @Test fun taskLockClearsAnUnconfirmedApprovalAndDisablesModelChoices() = withStudio {
        openSettings()
        activate("工具审批")
        val before = app.getSharedPreferences("studio-approval", Context.MODE_PRIVATE).getString("mode", null)
        val alternative = if (before == "AUTO") "完全权限" else "自动审批"
        selectRadio(alternative)
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "studio-selector-lock-").toFile()
        try {
            StudioPromptFixture.background(app, directory.resolve("turn.json"), "Lock fixture").use {
                val locked = checkNotNull(find(alternative) { it.radioControl()?.isEnabled == false }.radioControl())
                assertFalse(locked.chosen())
                click("返回")
                activate("模型与连接")
                assertFalse(radio("最高").isEnabled)
                click("返回")
                click("关闭")
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun focusingTheCustomFieldDoesNotReplaceAChoiceButSelectingItsRadioRestoresTheDraft() = withStudio {
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "studio-answer-").toFile()
        try {
            val ask = StudioPromptFixture.tools(app, directory.resolve("turn.json")).single { it.name == "ask_user_question" }
            runBlocking {
                withTimeout(60_000) {
                    for (restore in listOf(false, true)) {
                        val preset = if (restore) "从上次离开这个页面时保存的读数继续，重启后也保留上次读数" else "从零开始"
                        val question = async(Dispatchers.Default) {
                            ask.execute(Json.parseToJsonElement("""
                                {"question":"初始读数？","choices":[{"label":"$preset"}]}
                            """).jsonObject)
                        }
                        find("初始读数？")
                        scrollTo("自定义回答")
                        val draft = "从十开始"
                        val field = current().single { it.isEditable && !it.isPassword }
                        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, draft)
                        }))
                        find(draft)
                        selectRadio(preset)
                        scrollTo(draft)
                        val input = current().single { it.isEditable && !it.isPassword }
                        assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
                        find(draft) { it.isFocused }
                        if (restore) selectRadio("使用自定义回答")
                        capture(if (restore) "answer-custom" else "answer-preset")
                        activate("提交回答")
                        val answer = Json.parseToJsonElement(question.await()).jsonObject.getValue("answer").jsonObject
                        assertEquals(if (restore) draft else preset, answer.getValue("text").jsonPrimitive.content)
                        assertEquals(if (restore) null else "0", answer["choice_index"]?.jsonPrimitive?.content)
                        find("任务指令")
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
