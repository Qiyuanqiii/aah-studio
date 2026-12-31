package dev.aah

import android.content.Context
import android.content.res.Resources
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.BuildConfig
import dev.aah.lab.R
import dev.aah.lab.ToolApprovalDenied
import java.nio.file.Files
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated emulator only. Never save approval or model settings, grant permissions or call a model. */
@RunWith(AndroidJUnit4::class)
class StudioSelectorsDeviceTest : StudioUiFixture() {
    private fun openSettings() {
        if (current().any { it.matches(app.getString(R.string.studio_open_navigation)) }) click(app.getString(R.string.studio_open_navigation))
        click(app.getString(R.string.studio_settings_title))
        find(app.getString(R.string.studio_settings_title))
    }

    private fun activate(label: String) {
        scrollTo(label)
        click(label)
    }

    @Test fun localPlanEntryFollowsTheBuildFlagAndLeavesThemeSettingsReachable() = withStudio {
        openSettings()
        val plan = app.getString(R.string.studio_settings_plan)
        if (BuildConfig.LOCAL_CHATGPT) {
            activate(plan)
            scrollTo("管理 ChatGPT 用量")
            click(app.getString(R.string.studio_settings_back))
            find(app.getString(R.string.studio_settings_title))
        } else {
            assertFalse(current().any { it.matches(plan) })
        }
        activate(app.getString(R.string.studio_settings_theme))
        scrollTo(app.getString(R.string.studio_settings_theme_native))
        click(app.getString(R.string.studio_settings_back))
        scrollTo(app.getString(R.string.studio_settings_model))
        click(app.getString(R.string.studio_settings_close))
        find(app.getString(R.string.studio_home_task_input))
    }

    @Test fun modelChoicesAreExclusiveAndCancellingApprovalRestoresTheSavedMode() = withStudio {
        openSettings()
        activate(app.getString(R.string.studio_settings_model))
        // Selected radios need not expose ACTION_CLICK to accessibility services.
        if (radio(app.getString(R.string.studio_settings_reasoning_low)).chosen()) selectRadio(app.getString(R.string.studio_settings_reasoning_high))
        selectRadio(app.getString(R.string.studio_settings_reasoning_low))
        selectRadio(app.getString(R.string.studio_settings_reasoning_max))
        if (args.getString("studioUiEmpty") == "true") capture("reasoning")
        assertFalse(radio(app.getString(R.string.studio_settings_reasoning_low)).chosen())
        click(app.getString(R.string.studio_settings_back))
        activate(app.getString(R.string.studio_settings_approvals))
        val preferences = app.getSharedPreferences("studio-approval", Context.MODE_PRIVATE)
        val before = preferences.getString("mode", null)
        val alternative = if (before == "FULL") R.string.studio_approval_auto else R.string.studio_approval_full
        val save = if (before == "FULL") R.string.studio_approval_save else R.string.studio_approval_enable_full
        val warning = if (before == "FULL") R.string.studio_approval_restricted_warning
            else R.string.studio_approval_full_warning
        selectRadio(app.getString(alternative))
        scrollTo(app.getString(warning))
        scrollTo(app.getString(save))
        capture("approval-draft")
        withApprovalLanguage { labels, alternate ->
            assertTrue(radio(labels.getString(alternative)).chosen())
            scrollTo(labels.getString(warning))
            scrollTo(labels.getString(save))
            if (alternate) capture("approval-draft-alternate")
            activate(labels.getString(R.string.studio_cancel))
            activate(labels.getString(R.string.studio_settings_approvals))
            assertFalse(radio(labels.getString(alternative)).chosen())
            assertEquals(before, preferences.getString("mode", null))
            click(labels.getString(R.string.studio_settings_back))
            click(labels.getString(R.string.studio_settings_close))
        }
    }

    private fun withApprovalLanguage(checkDraft: (Resources, Boolean) -> Unit) {
        if (args.getString("studioUiEmpty") != "true" || !args.containsKey("studioCiProfile")) {
            return checkDraft(app.resources, false)
        }
        // Change only Studio's presentation language, while the unsaved radio choice is still open.
        val language = app.getSharedPreferences("studio-ui-language", Context.MODE_PRIVATE)
        check(!language.contains("choice")) { "Expected an empty CI language fixture" }
        val tag = if (app.resources.configuration.locales[0].language == "en") "zh-Hans" else "en"
        val labels = StudioUiLocaleFixture.follow(app, tag)
        try {
            assertTrue(language.edit().putString("choice", tag).commit())
            find(labels.getString(R.string.studio_settings_approvals))
            for (id in listOf(R.string.studio_approval_request, R.string.studio_approval_auto, R.string.studio_approval_full)) {
                assertNotEquals(app.getString(id), labels.getString(id))
                radio(labels.getString(id))
            }
            scrollTo(labels.getString(R.string.studio_approval_full_details))
            checkDraft(labels, true)
            find(labels.getString(R.string.studio_home_task_input))
            denyOfflineApproval(labels)
        } finally {
            assertTrue(language.edit().remove("choice").commit())
        }
        find(app.getString(R.string.studio_home_task_input))
        denyOfflineApproval(app.resources)
    }

    private fun denyOfflineApproval(labels: Resources) = runBlocking {
        val title = "审批 / Fixture"
        val message = "原文 · Task-42"
        val answer = async(Dispatchers.Main) {
            runCatching {
                suspendCoroutineUninterceptedOrReturn<String?> { StudioPromptFixture.requestApproval(app, title, message, it) }
            }
        }
        find(title)
        find(message)
        find(labels.getString(R.string.studio_approval_allow))
        find(labels.getString(R.string.studio_approval_deny))
        capture("approval-confirmation-${labels.configuration.locales[0].language}")
        click(labels.getString(R.string.studio_approval_deny))
        assertTrue(answer.await().exceptionOrNull() is ToolApprovalDenied)
    }

    @Test fun taskLockClearsAnUnconfirmedApprovalAndDisablesModelChoices() = withStudio {
        openSettings()
        activate(app.getString(R.string.studio_settings_approvals))
        val before = app.getSharedPreferences("studio-approval", Context.MODE_PRIVATE).getString("mode", null)
        val alternative = app.getString(if (before == "AUTO") R.string.studio_approval_full else R.string.studio_approval_auto)
        selectRadio(alternative)
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "studio-selector-lock-").toFile()
        try {
            StudioPromptFixture.background(app, directory.resolve("turn.json"), "Lock fixture").use {
                val locked = checkNotNull(find(alternative) { it.radioControl()?.isEnabled == false }.radioControl())
                assertFalse(locked.chosen())
                click(app.getString(R.string.studio_settings_back))
                activate(app.getString(R.string.studio_settings_model))
                assertFalse(radio(app.getString(R.string.studio_settings_reasoning_max)).isEnabled)
                click(app.getString(R.string.studio_settings_back))
                click(app.getString(R.string.studio_settings_close))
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
                        find(app.getString(R.string.studio_home_task_input))
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
