package dev.aah

import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.ModelVault
import dev.aah.lab.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files

/** Run against a clean emulator, including large fonts and disabled animations. Never submit a task. */
@RunWith(AndroidJUnit4::class)
class StudioInteractionPolishDeviceTest : StudioUiFixture() {
    @Test fun wideComposerResizesWithoutLosingDraftOrCoveringActions() {
        val screen = app.resources.configuration
        assumeTrue(args.getString("studioUiEmpty") == "true")
        assumeTrue(screen.screenWidthDp >= 1140 && screen.screenHeightDp >= 740 && screen.fontScale <= 1.1f)
        withStudio {
            val input = app.getString(R.string.studio_home_task_input)
            val expand = app.getString(R.string.studio_home_expand_input)
            val collapse = app.getString(R.string.studio_home_collapse_input)
            val draft = "Keep this draft while resizing."
            fun editor() = requireNotNull(find(input) { it.control()?.isEditable == true }.control())
            fun checkControls(resize: String) {
                val targets = listOf(
                    app.getString(R.string.studio_home_add_attachment),
                    app.getString(R.string.studio_home_tools),
                    resize,
                    app.getString(R.string.studio_home_connect_send),
                ).map { target(it) }
                for ((i, hit) in targets.withIndex()) {
                    assertTrue(targets.drop(i + 1).none { Rect.intersects(hit, it) })
                }
                assertEquals(1, current().count { it.isEditable })
                assertEquals(draft, editor().text.toString())
            }
            check(editor().text.isNullOrEmpty()) { "Refusing to replace an existing draft" }
            assertTrue(editor().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, draft)
            }))
            find(draft)
            val compact = settledBounds(input) { it.isEditable }
            val caret = editor().textSelectionStart
            checkControls(expand)
            tap(expand)
            find(collapse)
            val expanded = settledBounds(input) { it.isEditable }
            assertTrue(expanded.height() > compact.height())
            checkControls(collapse)
            assertEquals(caret, editor().textSelectionStart)
            capture("composer-expanded")
            // Dismissing a deferred send must leave the current draft expanded.
            assertTrue("Require an unconfigured emulator", ModelVault(app).load() == null)
            tap(app.getString(R.string.studio_home_connect_send))
            find(app.getString(R.string.studio_settings_model))
            click(app.getString(R.string.studio_settings_close))
            find(collapse)
            checkControls(collapse)
            assertEquals(expanded.height(), settledBounds(input) { it.isEditable }.height())
            tap(collapse)
            find(expand)
            assertEquals(compact.height(), settledBounds(input) { it.isEditable }.height())
            checkControls(expand)
            assertEquals(caret, editor().textSelectionStart)
            clearComposerDraft()
        }
    }

    @Test fun taskGroupsExposeOnlyTheActiveTabAndKeepItAfterCancellingBudget() = withStudio(phone = true) {
        assumeTrue(args.getString("studioUiEmpty") == "true")
        target(app.getString(R.string.studio_home_chat), selected = true)
        click(app.getString(R.string.studio_home_tasks))
        find("暂无执行中的任务")
        target(app.getString(R.string.studio_home_tasks), selected = true)
        val heading = find(app.getString(R.string.studio_home_tasks)) { it.isHeading }.bounds()
        val budget = target("预算")
        assertFalse(heading.isEmpty || Rect.intersects(heading, budget))
        if (current().any { it.matches("开启通知") }) {
            val notifications = target("开启通知")
            assertFalse(Rect.intersects(heading, notifications) || Rect.intersects(notifications, budget))
        }
        target("执行中", selected = true)
        click("等我处理")
        find("暂无待处理任务")
        target("等我处理", selected = true)
        assertFalse(current().any { it.matches("执行中") && it.control()?.isSelected == true })
        assertFalse(current().any { it.matches("输入任务") })
        capture("task-pending")
        click("预算")
        find("新任务预算")
        click("取消")
        find("暂无待处理任务")
        target("等我处理", selected = true)
    }

    @Test fun longDraftSurvivesBothMenusAndTheSendActionFollowsInput() = withStudio {
        assumeTrue(args.getString("studioUiEmpty") == "true")
        val send = app.getString(R.string.studio_home_connect_send)
        val draft = "为日程列表添加离线筛选功能，保留原有数据和已选择的日期。".repeat(5)
        fun edit(value: String) {
            val field = requireNotNull(find(app.getString(R.string.studio_home_task_input)) { it.control()?.isEditable == true }.control())
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }))
        }
        find(send) { it.control()?.isEnabled == false }
        click(app.getString(R.string.studio_home_task_input))
        find(app.getString(R.string.studio_home_task_input)) { it.control()?.isFocused == true }
        edit(draft)
        find(draft)
        find(send) { it.control()?.isEnabled == true }
        val add = target(app.getString(R.string.studio_home_add_attachment))
        val tools = target(app.getString(R.string.studio_home_tools))
        val submit = target(send)
        assertFalse(Rect.intersects(add, tools) || Rect.intersects(tools, submit) || Rect.intersects(add, submit))
        capture("draft")
        tap(app.getString(R.string.studio_home_tools))
        find(app.getString(R.string.studio_home_workspace_files))
        find(app.getString(R.string.studio_home_compile_test))
        capture("tools")
        back()
        find(draft)
        click(app.getString(R.string.studio_home_task_input))
        find(draft) { it.isFocused }
        tap(app.getString(R.string.studio_home_add_attachment))
        find(app.getString(R.string.studio_home_add_file))
        find(app.getString(R.string.studio_home_add_database))
        back()
        find(draft)
        edit("   ")
        find(send) { it.control()?.isEnabled == false }
        clearComposerDraft()
    }

    @Test fun firstSendOpensModelDirectlyAndInvalidSettingsKeepTheDraft() = withStudio {
        assumeTrue(args.getString("studioUiEmpty") == "true")
        val vault = ModelVault(app)
        assertTrue("The test requires a fresh install without provider credentials", vault.load() == null)
        val draft = "Synthetic settings smoke test; do not send."
        fun edit(label: String, text: String) {
            val field = requireNotNull(find(label) { it.control()?.isEditable == true }.control())
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }))
        }
        edit(app.getString(R.string.studio_home_task_input), draft)
        find(draft)
        click(app.getString(R.string.studio_home_connect_send))
        find(app.getString(R.string.studio_settings_model))
        edit("Base URL", "not-an-https-endpoint")
        // Changing the destination intentionally replaces the key state. Wait for the new form.
        find("Base URL") { it.control()?.text?.toString() == "not-an-https-endpoint" }
        val fixtureKey = "test-only-key"
        edit("API Key", fixtureKey)
        // ACTION_SET_TEXT returns before Compose publishes the masked value and reflows the form.
        find("API Key") { it.control()?.text?.length == fixtureKey.length }
        val saveAndSend = app.getString(R.string.studio_settings_save_send)
        scrollTo(saveAndSend)
        tap(saveAndSend)
        find(app.getString(R.string.studio_settings_invalid_endpoint))
        capture("invalid-endpoint")
        assertTrue(vault.load() == null)
        click(app.getString(R.string.studio_settings_close))
        find(draft)
        click(app.getString(R.string.studio_home_connect_send))
        find("Base URL")
        scrollTo(saveAndSend)
        click(app.getString(R.string.studio_settings_close))
        find(draft)
        clearComposerDraft()
    }

    @Test fun backgroundTaskDisablesApprovalChangesUntilIdle() = withStudio(phone = true) {
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "studio-polish-").toFile()
        try {
            click(app.getString(R.string.studio_settings_title))
            scrollTo(app.getString(R.string.studio_settings_approvals))
            click(app.getString(R.string.studio_settings_approvals))
            val request = app.getString(R.string.studio_approval_request)
            val save = app.getString(R.string.studio_approval_save)
            val enableFull = app.getString(R.string.studio_approval_enable_full)
            find(request) { it.control()?.isEnabled == true }
            StudioPromptFixture.background(app, directory.resolve("turn.json"), "Local fixture").use {
                find(request) { it.control()?.isEnabled == false }
                scrollTo(app.getString(R.string.studio_approval_locked))
                assertFalse(current().any { it.matches(save) || it.matches(enableFull) })
            }
            scrollTo(request)
            find(request) { it.control()?.isEnabled == true }
            back()
            click(app.getString(R.string.studio_settings_close))
            find(app.getString(R.string.studio_home_task_input))
        } finally {
            directory.deleteRecursively()
        }
    }
}
