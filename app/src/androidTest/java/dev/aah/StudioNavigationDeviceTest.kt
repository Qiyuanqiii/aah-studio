package dev.aah

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.R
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
class StudioNavigationDeviceTest : StudioUiFixture() {
    // A light high-contrast selection has a visible outline but the same fill as the track.
    // Measure both side edges at icon and label height, away from the glyphs.
    private fun Bitmap.edgeBands(rect: Rect): List<Int> {
        val width = rect.width() / 8
        val radius = rect.height() / 20
        return listOf(0.28f, 0.76f).flatMap { fraction ->
            val center = rect.top + (rect.height() * fraction).toInt()
            listOf(rect.left, rect.right - width).map { start ->
                val spans = IntArray(2 * radius + 1) { row ->
                    var low = 255
                    var high = 0
                    for (x in start until start + width) {
                        val color = getPixel(x, center - radius + row)
                        val shade = (Color.red(color) + 2 * Color.green(color) + Color.blue(color)) / 4
                        low = minOf(low, shade)
                        high = maxOf(high, shade)
                    }
                    high - low
                }
                spans.sort()
                spans[radius]
            }
        }
    }

    @Test fun phoneTabHighlightMovesWithBothIconAndLabel() = withStudio(phone = true) {
        val tabs = listOf(R.string.studio_home_chat, R.string.studio_home_projects,
            R.string.studio_home_tasks, R.string.studio_home_library).map { app.getString(it) }
        ui.waitForIdle(500, 5_000)
        val bounds = tabs.associateWith { target(it) }
        fun sample(active: String): Map<String, List<Int>> {
            target(active, selected = true)
            ui.waitForIdle(500, 5_000)
            for (tab in tabs) {
                assertEquals("Hit area moved: $tab", bounds.getValue(tab), target(tab))
                assertEquals(tab, tab == active, current().any { it.matches(tab) && it.control()?.isSelected == true })
            }
            val shot = requireNotNull(ui.takeScreenshot())
            val screen = if (shot.config == Bitmap.Config.HARDWARE) {
                try {
                    requireNotNull(shot.copy(Bitmap.Config.ARGB_8888, false))
                } finally {
                    shot.recycle()
                }
            } else shot
            return try {
                bounds.mapValues { (_, rect) -> screen.edgeBands(rect) }
            } finally {
                screen.recycle()
            }
        }
        var before = sample(tabs.first())
        capture("conversation")
        for (tab in tabs.drop(1) + tabs.first()) {
            tap(tab)
            val after = sample(tab)
            val edges = after.getValue(tab).zip(before.getValue(tab)) { on, off -> on - off }
            assertTrue("$tab: selection must cover icon and label ($edges)", edges.all { it >= 4 })
            before = after
        }
    }

    @Test fun singleComposerKeepsDraftAcrossDestinations() = withStudio(phone = true) {
        val input = current().single { it.isEditable && !it.isPassword }
        val draft = "Studio navigation fixture"
        assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, draft)
        }))
        find(draft)
        click(app.getString(R.string.studio_home_projects))
        find(app.getString(R.string.studio_home_private_workspace))
        click(app.getString(R.string.studio_home_tasks))
        find("预算")
        val firstUse = args.getString("studioUiEmpty") == "true"
        if (firstUse) {
            click("输入任务")
            // On CI the soft keyboard is forced on. Focus alone can precede its first frame.
            val expectKeyboard = args.containsKey("studioCiProfile")
            settledBounds(draft) { field ->
                field.isFocused && (!expectKeyboard || current().none { it.matches(app.getString(R.string.studio_home_library)) })
            }
            if (current().none { it.matches(app.getString(R.string.studio_home_library)) && it.refresh() && it.isVisibleToUser }) back()
        }
        tap(app.getString(R.string.studio_home_library))
        if (firstUse) {
            find(app.getString(R.string.studio_home_no_works))
            find(app.getString(R.string.studio_home_new_project))
        }
        find(app.getString(R.string.studio_home_library)) { generateSequence(it) { node -> node.parent }.any { node -> node.isSelected } }
        click(app.getString(R.string.studio_home_chat))
        find(draft)
        assertEquals(1, current().count { it.isEditable })
        click(app.getString(R.string.studio_home_add_attachment))
        find(app.getString(R.string.studio_home_add_file))
        find(app.getString(R.string.studio_home_add_database))
        find(app.getString(R.string.studio_home_shizuku_files))
        assertFalse(current().any { it.matches(app.getString(R.string.studio_home_build_apk)) || it.matches("无障碍设置") })
        back()
        find(draft)
        if (firstUse) {
            // The empty workspace is already composing in the new-conversation slot.
            click(app.getString(R.string.studio_home_new_chat))
            find(draft)
        }
        clearComposerDraft()
        assertFalse(current().any { it.matches(draft) })
        click(app.getString(R.string.studio_home_draft_undo))
        find(draft)
        clearComposerDraft()
    }

    private fun selectSettingsPage(title: Int) {
        val label = app.getString(title)
        scrollTo(label)
        click(label)
    }

    @Test fun settingsSubpagesReturnToTheSameIndex() = withStudio(phone = true) {
        click(app.getString(R.string.studio_settings_title))
        find(app.getString(R.string.studio_settings_application))
        assertFalse(current().any { it.matches("API Key") || it.isEditable })
        selectSettingsPage(R.string.studio_settings_model)
        find("Base URL")
        find("API Key")
        capture("settings-compact-model")
        back()
        selectSettingsPage(R.string.studio_settings_approvals)
        scrollTo(app.getString(R.string.studio_approval_full))
        click(app.getString(R.string.studio_settings_back))
        selectSettingsPage(R.string.studio_settings_connections)
        val configure = app.getString(R.string.studio_settings_connections_open)
        scrollTo(configure)
        click(configure)
        settledBounds("MCP 端点") { it.isEditable && it.isEnabled }
        back()
        // Accessibility can see the parent before the nested dialog finishes handing back focus.
        // Keep both system Back events and wait for a stable, enabled parent between them.
        settledBounds(configure) { it.isEnabled && it.isVisibleToUser }
        back()
        find(app.getString(R.string.studio_settings_title))
        click(app.getString(R.string.studio_settings_close))
        find(app.getString(R.string.studio_home_task_input))
    }

    @Test fun wideSettingsKeepTheSelectedSectionInTheRail() = withStudio {
        assumeTrue(app.resources.configuration.screenWidthDp >= 800)
        if (current().any { it.matches(app.getString(R.string.studio_open_navigation)) }) click(app.getString(R.string.studio_open_navigation))
        click(app.getString(R.string.studio_settings_title))
        find(app.getString(R.string.studio_settings_application))
        selectSettingsPage(R.string.studio_settings_theme)
        val theme = app.getString(R.string.studio_settings_theme)
        find(theme) { it.control()?.chosen() == true }
        find(app.getString(R.string.studio_settings_theme_mist))
        capture("settings-wide-appearance")
        selectSettingsPage(R.string.studio_settings_model)
        find(app.getString(R.string.studio_settings_model)) { it.control()?.chosen() == true }
        find(theme) { it.control()?.chosen() == false }
        find("API Key")
        back()
        find(app.getString(R.string.studio_settings_choose_section))
    }

    @Test fun backgroundProgressStaysOutOfTheDisplayedConversation() = withStudio(phone = true) {
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "studio-active-").toFile()
        val goal = "Background fixture goal"
        try {
            // A completed local build supplies a real, unrelated displayed turn for this run.
            if (args.getString("studioUiBuiltProject") == "true") find("已完成")
            StudioPromptFixture.background(app, directory.resolve("turn.json"), goal).use {
                click(app.getString(R.string.studio_settings_title))
                selectSettingsPage(R.string.studio_settings_model)
                find(app.getString(R.string.studio_settings_model_locked))
                click(app.getString(R.string.studio_settings_close))
                find(app.getString(R.string.studio_home_task_input))
                assertFalse(current().any { it.matches(goal) || it.matches(app.getString(R.string.studio_home_cancel_task)) })
            }
            click(app.getString(R.string.studio_settings_title))
            selectSettingsPage(R.string.studio_settings_model)
            scrollTo(app.getString(R.string.studio_settings_save_model))
            click(app.getString(R.string.studio_settings_close))
            find(app.getString(R.string.studio_home_task_input))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun promptOverSettingsSavesTheChoiceAndPlanWithoutClosingTheForm() = withStudio {
        if (current().any { it.matches(app.getString(R.string.studio_open_navigation)) }) click(app.getString(R.string.studio_open_navigation))
        click(app.getString(R.string.studio_settings_title))
        selectSettingsPage(R.string.studio_settings_model)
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
                    capture("question")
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
                    capture("plan")
                    click("批准并继续")
                    assertEquals("approved", Json.parseToJsonElement(plan.await()).jsonObject.getValue("status").jsonPrimitive.content)
                }
            }
            find("API Key")
            click(app.getString(R.string.studio_settings_close))
            find(app.getString(R.string.studio_home_task_input))
        } finally {
            directory.deleteRecursively()
        }
    }
}
