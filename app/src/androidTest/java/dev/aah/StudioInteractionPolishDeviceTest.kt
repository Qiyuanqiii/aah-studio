package dev.aah

import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.ModelVault
import dev.aah.lab.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files

/** Run against a clean emulator, including large fonts and disabled animations. Never submit a task. */
@RunWith(AndroidJUnit4::class)
class StudioInteractionPolishDeviceTest : StudioUiFixture() {
    @Test fun taskGroupsExposeOnlyTheActiveTabAndKeepItAfterCancellingBudget() = withStudio(phone = true) {
        assumeTrue(args.getString("studioUiEmpty") == "true")
        target("对话", selected = true)
        click("任务")
        find("暂无执行中的任务")
        target("任务", selected = true)
        val heading = find("任务") { it.isHeading }.bounds()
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
        val send = "连接模型后发送"
        val draft = "为日程列表添加离线筛选功能，保留原有数据和已选择的日期。".repeat(5)
        fun edit(value: String) {
            val field = requireNotNull(find("任务指令") { it.control()?.isEditable == true }.control())
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }))
        }
        find(send) { it.control()?.isEnabled == false }
        click("任务指令")
        find("任务指令") { it.control()?.isFocused == true }
        edit(draft)
        find(draft)
        find(send) { it.control()?.isEnabled == true }
        val add = target("添加附件")
        val tools = target("工具")
        val submit = target(send)
        assertFalse(Rect.intersects(add, tools) || Rect.intersects(tools, submit) || Rect.intersects(add, submit))
        capture("draft")
        tap("工具")
        find("工作区文件")
        find("编译测试")
        capture("tools")
        back()
        find(draft)
        click("任务指令")
        find(draft) { it.isFocused }
        tap("添加附件")
        find("添加文件")
        find("添加 SQLite 数据库")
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
        edit("任务指令", draft)
        find(draft)
        click("连接模型后发送")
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
        click("连接模型后发送")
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
            find("请求审批") { it.control()?.isEnabled == true }
            StudioPromptFixture.background(app, directory.resolve("turn.json"), "Local fixture").use {
                find("请求审批") { it.control()?.isEnabled == false }
                assertFalse(current().any { it.matches("保存") || it.matches("启用完全权限") })
            }
            find("请求审批") { it.control()?.isEnabled == true }
            back()
            click(app.getString(R.string.studio_settings_close))
            find("任务指令")
        } finally {
            directory.deleteRecursively()
        }
    }
}
