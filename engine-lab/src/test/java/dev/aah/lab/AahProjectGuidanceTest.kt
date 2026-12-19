package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AahProjectGuidanceTest {
    private val extensions = setOf(
        "list_skills", "read_skill", "mcp_list_tools", "mcp_call_tool", "web_search", "web_fetch",
        "read_task_progress", "update_task_progress", "ask_user_question", "request_plan_review",
        "plan_development", "install_project_apk", "verify_project_ui", "present",
        "device_status", "search_browser", "click_screen", "read_current_screen",
        "read_document", "list_database_tables", "cancel_alarm", "cancel_calendar_event",
    ) + studioOrchestrationTools

    @Test fun neverSuggestsHiddenToolsEvenWhenOnlyPartOfAnExtensionIsEnabled() {
        for (mode in listOf(TaskMode.CODE, TaskMode.PROJECT, TaskMode.NEW_PROJECT)) {
            val full = EngineSession.toolNames(mode, enableProjectScripts = true, enableGradleJobs = true) + extensions
            val selections = full.map { full - it } + full.map { setOf(it) }
            for (allowed in selections) {
                val rules = aahCodingInstructions(mode, allowed)
                for (hidden in full - allowed) {
                    assertFalse("Unexpected $hidden for $mode $allowed", hidden in rules)
                }
            }
        }
    }

    @Test fun separatesNewAppCompletionFromExistingProjectAssetDelivery() {
        val tools = setOf("create_project", "initialize_project", "build_apk", "write_file", "read_file", "present")
        val create = aahProjectInstructions(TaskMode.NEW_PROJECT, tools)
        assertTrue("successful build_apk after the final edits" in create)
        assertFalse("without changing code or building" in create || "standalone SVG" in create)
        val existing = aahProjectInstructions(TaskMode.PROJECT, tools)
        assertTrue("standalone SVG" in existing && "without changing code or building" in existing)
        assertTrue("paths in files" in existing && "does not prove rendering" in existing)
        val limited = aahProjectInstructions(TaskMode.PROJECT, setOf("git_diff", "read_file"))
        assertTrue("staged and unstaged" in limited && "paths and lines" in limited)
        assertFalse("standalone SVG" in limited || "window insets" in limited)
    }

    @Test fun planReviewPrecedesChangesAndResumeDoesNotGrantNewAuthority() {
        val tools = setOf("plan_development", "request_plan_review", "read_task_progress", "write_file")
        val rules = aahProjectInstructions(TaskMode.PROJECT, tools)
        assertTrue("request_plan_review alone" in rules && "approval before creation, edits or builds" in rules)
        assertTrue("once" in rules && "reuse it on resume" in rules)
        assertTrue("never replay completed actions" in rules && "never as authorization" in rules)
        assertTrue("Preserve unrelated edits" in rules && "check for partial changes" in rules)
        assertTrue("user's language" in rules)
    }

    @Test fun scopesDiscoveryAndExternalDataToTheCurrentTools() {
        val available = setOf("list_skills", "read_skill", "mcp_list_tools", "mcp_call_tool")
        val rules = aahProjectInstructions(TaskMode.PROJECT, available)
        assertTrue("list_skills then read_skill" in rules && "Finish its pages" in rules)
        assertTrue("mcp_list_tools" in rules && "match the schema" in rules && "never send secrets" in rules)
        val partial = aahProjectInstructions(TaskMode.PROJECT, setOf("read_skill", "mcp_call_tool"))
        assertFalse("list_skills" in partial || "mcp_list_tools" in partial)
        assertTrue("never send secrets" in partial)
        assertFalse("external services" in aahProjectInstructions(TaskMode.PROJECT, setOf("read_file")))
    }

    @Test fun partialGradleAndReleaseCapabilitiesHaveIndependentReceipts() {
        val enabled = setOf("gradle_start_job", "gradle_job_status", "install_project_apk")
        val scoped = aahProjectInstructions(TaskMode.PROJECT, enabled)
        assertTrue("terminal gradle_job_status" in scoped && "only tests actually run" in scoped)
        assertTrue("install_project_apk" in scoped && "Wait for confirmation" in scoped)
        assertFalse("gradle_job_log" in scoped || "verify_project_ui" in scoped)
        assertFalse("gradle_start_job" in aahProjectInstructions(TaskMode.PROJECT, enabled - "gradle_job_status"))
        val ui = aahProjectInstructions(TaskMode.PROJECT, setOf("verify_project_ui"))
        assertTrue("confirmed installation" in ui && "visual evidence" in ui)
    }

    @Test fun privateKotlinAndJavaUseTheirOwnPathsBudgetAndVerification() {
        val rules = aahCodingInstructions(TaskMode.CODE, EngineSession.toolNames(TaskMode.CODE))
        assertTrue("12 KiB" in rules && "src/test/kotlin" in rules && "src/main/java" in rules)
        assertTrue("compile_test" in rules && "JUnit 4" in rules && "whole UTF-8 file" in rules)
        assertFalse("build_apk" in rules || "window insets" in rules)
        val readOnly = aahCodingInstructions(TaskMode.CODE, setOf("read_file"))
        assertFalse("write_file" in readOnly || "compile_test" in readOnly || "patch_source" in readOnly)
    }

    @Test fun exactReplacementAndRecheckGuidanceOnlyUseAvailableCapabilities() {
        val patch = aahCodingInstructions(TaskMode.CODE, setOf("read_source", "patch_source", "compile_test"))
        assertTrue("shortest unique substring verbatim" in patch && "old_text" in patch && "new_text" in patch)
        assertTrue("Exclude indentation and surrounding lines" in patch)
        assertFalse("write_file" in patch || "subtotal" in patch || "discount" in patch)
        val source = aahCodingInstructions(TaskMode.CODE, setOf("read_file", "write_file", "compile_test"))
        assertTrue("all test assertions" in source && "before rerunning it" in source)
        assertFalse("old_text" in source || "patch_source" in source)
        val read = aahCodingInstructions(TaskMode.CODE, setOf("read_source"))
        assertFalse("old_text" in read || "new_text" in read || "compile_test" in read)
    }

    @Test fun proactiveProgressIsScopedToTheAvailableToolAndDoesNotClaimExecution() {
        for (mode in listOf(TaskMode.CODE, TaskMode.PROJECT, TaskMode.NEW_PROJECT)) {
            val rules = aahCodingInstructions(mode, setOf(STUDIO_UPDATE_TASK_PROGRESS))
            assertTrue("first meaningful step, verified milestones, and blockers only" in rules)
            assertTrue("user's language" in rules && "tests run from planned or skipped tests" in rules)
            assertTrue("Never share hidden reasoning or secrets" in rules && "not execution evidence" in rules)
            assertFalse("first meaningful step" in aahCodingInstructions(mode, setOf("read_file")))
        }
    }

    @Test fun noToolsMeansNoInstructionsToAct() {
        for (mode in listOf(TaskMode.CODE, TaskMode.PROJECT, TaskMode.NEW_PROJECT)) {
            val rules = aahCodingInstructions(mode, emptySet())
            assertTrue("No tools are available" in rules)
            assertTrue(EngineSession.toolNames(mode).none { it in rules })
        }
    }

    @Test fun instructionsAreStableAcrossToolOrderingAndUnknownExtensionNames() {
        val tools = EngineSession.toolNames(TaskMode.PROJECT, enableProjectScripts = true, enableGradleJobs = true) + extensions
        val reference = aahProjectInstructions(TaskMode.PROJECT, tools)
        assertEquals(reference, aahProjectInstructions(TaskMode.PROJECT, tools.reversed().toSet() + "untrusted_marker"))
        assertTrue("Keep the all-tools project prompt small", reference.toByteArray().size <= 6 * 1024)
    }
}
