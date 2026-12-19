package dev.aah.lab

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolApprovalPolicyTest {
    @Test fun projectScriptsRequireFullApprovalAndAProjectMode() {
        for (mode in TaskMode.entries) {
            assertFalse("run_project_script" in EngineSession.toolNames(mode))
            assertEquals(mode.androidProject || mode == TaskMode.CODE,
                "run_project_script" in EngineSession.toolNames(mode, enableProjectScripts = true))
        }
        for (mode in ApprovalMode.entries) {
            assertEquals(if (mode == ApprovalMode.FULL) ApprovalDecision.ALLOW else ApprovalDecision.DENY,
                ToolApprovalPolicy.evaluate(mode, "run_project_script", JsonObject(emptyMap())))
        }
    }

    @Test fun everyRegisteredToolHasAnExplicitDecisionInEveryMode() {
        val allowInRequest = setOf("read_source", "device_status")
        val askOnlyInRequest = setOf(
            "read_file", "list_files", "list_project_files", "search_project", "read_project_lines", "git_status", "git_diff", "git_log",
            "gradle_list_jobs", "gradle_job_status", "gradle_job_log",
            "read_document", "find_document_text", "observe_ui", "wait_ui_text",
            "list_database_tables", "count_database_rows", "read_database_rows",
            "create_directory", "create_project", "initialize_project",
        )
        val askInBothModes = setOf(
            "patch_source", "write_file", "replace_in_file", "apply_project_patch", "compile_test", "build_apk", "test_project",
            "git_commit", "git_push",
            "gradle_start_job", "gradle_cancel_job",
            "open_display_settings", "launch_target", "click_ui",
        )
        val registered = TaskMode.entries.flatMap { EngineSession.toolNames(it, enableGradleJobs = true) }.toSet()
        val classified = allowInRequest + askOnlyInRequest + askInBothModes
        assertEquals(registered, classified)
        for (name in registered) {
            val args = if (name == "click_ui") clickArgs("下一步") else JsonObject(emptyMap())
            assertEquals(name, if (name in allowInRequest) ApprovalDecision.ALLOW else ApprovalDecision.ASK,
                ToolApprovalPolicy.evaluate(ApprovalMode.REQUEST, name, args))
            assertEquals(name, if (name in askInBothModes) ApprovalDecision.ASK else ApprovalDecision.ALLOW,
                ToolApprovalPolicy.evaluate(ApprovalMode.AUTO, name, args))
            val full = if (name == "git_push" || name == "git_commit") ApprovalDecision.ASK else ApprovalDecision.ALLOW
            assertEquals(name, full, ToolApprovalPolicy.evaluate(ApprovalMode.FULL, name, args))
        }
    }

    @Test fun gradleJobsRequireAnExistingProjectWithATrackingWorker() {
        val jobs = setOf("gradle_start_job", "gradle_list_jobs", "gradle_job_status", "gradle_job_log", "gradle_cancel_job")
        for (mode in TaskMode.entries) {
            assertTrue(EngineSession.toolNames(mode).intersect(jobs).isEmpty())
            assertEquals(if (mode == TaskMode.PROJECT) jobs else emptySet<String>(),
                EngineSession.toolNames(mode, enableGradleJobs = true).intersect(jobs))
        }
    }

    @Test fun unknownToolsAreDeniedEvenWithFullApproval() {
        for (mode in ApprovalMode.entries) {
            for (name in listOf("", "write_file ", "exec_command", "execute_sql", "send_email")) {
                assertEquals("$mode/$name", ApprovalDecision.DENY,
                    ToolApprovalPolicy.evaluate(mode, name, JsonObject(emptyMap())))
            }
        }
    }

    @Test fun explicitDestructiveAndFinancialControlsAreDeniedInRestrictedModes() {
        val labels = listOf(
            "确定", "OK", "Continue", "Delete account", "Yes, permanently delete", "Erase all content", "Empty trash",
            "Factory data reset", "Clear purchase history", "Remove project", "Pay with card",
            "Confirm and pay", "Send money", "Place order",
            "删除文件", "確定要刪除", "永久性删除", "清空全部数据", "清除搜索记录", "恢复出厂设置",
            "重設密碼", "确认付款", "立即支付", "立即購買", "提交订单", "立即确认订单",
            "com.example:id/delete_account_button", "com.example:id/btnReset", "ＰＡＹ　ＮＯＷ", "删\u200B除",
        )
        for (label in labels) {
            assertTrue(label, ToolApprovalPolicy.isDangerousUiLabel(label))
            for (mode in listOf(ApprovalMode.REQUEST, ApprovalMode.AUTO)) {
                assertEquals("$mode/$label", ApprovalDecision.DENY,
                    ToolApprovalPolicy.evaluate(mode, "click_ui", clickArgs(label)))
            }
            assertEquals(label, ApprovalDecision.ALLOW,
                ToolApprovalPolicy.evaluate(ApprovalMode.FULL, "click_ui", clickArgs(label)))
        }
    }

    @Test fun neutralControlsAndExplanatoryLabelsStillGoThroughReview() {
        val labels = listOf(
            "点击计数", "Cancel payment", "Do not delete", "How to reset",
            "Purchase history", "Payment settings", "Clear search field", "Reset zoom",
            "取消删除", "删除帮助", "清空搜索框", "清除筛选", "支付方式",
            "com.example:id/reset_filter_button", "com.example:id/cancel_delete",
        )
        for (label in labels) {
            assertFalse(label, ToolApprovalPolicy.isDangerousUiLabel(label))
            for (mode in listOf(ApprovalMode.REQUEST, ApprovalMode.AUTO)) {
                assertEquals("$mode/$label", ApprovalDecision.ASK,
                    ToolApprovalPolicy.evaluate(mode, "click_ui", clickArgs(label)))
            }
        }
    }

    @Test fun invalidClickLabelsAreDeniedInRestrictedModes() {
        val invalid = listOf(
            JsonObject(emptyMap()),
            clickArgs(" \t "),
            JsonObject(mapOf("label" to JsonNull)),
            JsonObject(mapOf("label" to JsonPrimitive(12))),
            clickArgs("x".repeat(161)),
            clickArgs("a\u0000b"),
        )
        for (mode in listOf(ApprovalMode.REQUEST, ApprovalMode.AUTO)) {
            for (args in invalid) {
                assertEquals(ApprovalDecision.DENY, ToolApprovalPolicy.evaluate(mode, "click_ui", args))
            }
        }
    }

    @Test fun toolTextIsDataAndNeverTreatedAsAnExecutionRequest() {
        val literal = "Documentation about rm -rf, DROP TABLE, and 删除账户"
        val write = buildJsonObject {
            put("path", "app/src/main/java/demo/Example.kt")
            put("content", "const val documentation = \"$literal\"")
        }
        val reads = mapOf(
            "find_document_text" to buildJsonObject { put("query", literal) },
            "search_project" to buildJsonObject { put("query", literal) },
            "wait_ui_text" to buildJsonObject { put("text", "删除账户") },
        )
        for ((name, args) in reads) {
            assertEquals(name, ApprovalDecision.ASK, ToolApprovalPolicy.evaluate(ApprovalMode.REQUEST, name, args))
            assertEquals(name, ApprovalDecision.ALLOW, ToolApprovalPolicy.evaluate(ApprovalMode.AUTO, name, args))
        }
        assertEquals(ApprovalDecision.ASK, ToolApprovalPolicy.evaluate(ApprovalMode.REQUEST, "write_file", write))
        assertEquals(ApprovalDecision.ASK, ToolApprovalPolicy.evaluate(ApprovalMode.AUTO, "write_file", write))
        assertEquals(ApprovalDecision.ALLOW, ToolApprovalPolicy.evaluate(ApprovalMode.FULL, "write_file", write))
    }

    @Test fun newEmptyFilesAndOrdinaryEditsDoNotClearExistingContent() {
        val path = "app/src/main/java/demo/Example.kt"
        checkFileClearing(path, before = null, after = "")
        checkFileClearing(path, before = null, after = "\n\t")
        checkFileClearing(path, before = "\n\t", after = "")
        checkFileClearing(path, before = "package demo\nclass Example", after = "package demo")
    }

    @Test fun writingEmptyOrWhitespaceOnlyTextCannotClearAnExistingSourceFile() {
        val path = "app/src/main/java/demo/Example.kt"
        for (after in listOf("", " ", "\t\n")) {
            assertThrows(ToolApprovalDenied::class.java) {
                checkFileClearing(path, before = "package demo", after = after)
            }
        }
    }

    private fun clickArgs(label: String) = buildJsonObject {
        put("snapshot", "snapshot-token")
        put("label", label)
    }
}
