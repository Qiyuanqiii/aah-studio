package dev.aah.lab

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AahProjectInstructionsTest {
    @Test fun distinguishesFileDiscoveryFromIndependentReads() {
        val editor = setOf("replace_in_file")
        for (read in listOf("read_file", "read_project_lines")) {
            val available = setOf("list_files", read)
            val rules = aahProjectInstructions(TaskMode.PROJECT, editor + available)
            assertTrue("unknown, call list_files and wait for its result" in rules)
            assertTrue("Batch independent reads" in rules)
            for (limited in listOf(available, editor + read, editor + "list_files")) {
                assertFalse("call list_files" in aahProjectInstructions(TaskMode.PROJECT, limited))
            }
        }
    }

    @Test fun guidesScreenEditsOnlyWhenSourceEditsAreAvailable() {
        val readAndBuild = setOf("list_files", "read_file", "build_apk")
        assertFalse("window insets" in aahProjectInstructions(TaskMode.PROJECT, readAndBuild))
        for (editor in listOf("write_file", "replace_in_file", "apply_project_patch")) {
            for (mode in listOf(TaskMode.PROJECT, TaskMode.NEW_PROJECT)) {
                val rules = aahProjectInstructions(mode, readAndBuild + editor)
                assertTrue("window insets" in rules && "safeDrawingPadding()" in rules)
                assertTrue("unless insets are already handled" in rules)
            }
        }
    }

    @Test fun describesTheWriteLimitEnforcedByTheSelectedToolSet() {
        val limited = setOf("write_file")
        val full = limited + "build_apk"
        assertTrue("12 KiB" in aahProjectInstructions(TaskMode.PROJECT, limited))
        assertTrue("48 KiB" in aahProjectInstructions(TaskMode.PROJECT, full))
    }

    @Test fun instructionsStayWithinCurrentProjectAndAvailableTools() {
        val limited = aahProjectInstructions(TaskMode.PROJECT, setOf("read_file", "replace_in_file"))
        assertTrue("selected project" in limited)
        assertTrue("replace_in_file" in limited)
        assertTrue("first action" in limited)
        assertTrue("read-only" in limited)
        for (tool in listOf("build_apk", "create_project", "initialize_project", "apply_project_patch")) {
            assertFalse(tool in limited)
        }
    }

    @Test fun distinguishesAuthorizedCreationFromAnExistingProject() {
        val enabled = setOf("create_project", "initialize_project", "apply_project_patch", "build_apk")
        val create = aahProjectInstructions(TaskMode.NEW_PROJECT, enabled)
        val existing = aahProjectInstructions(TaskMode.PROJECT, enabled)
        assertTrue("first call create_project" in create && "initialize_project" !in create)
        assertTrue("initialize_project" in existing && "create_project" !in existing)
        for (rules in listOf(create, existing)) {
            assertTrue("apply_project_patch" in rules)
            assertTrue("build_apk" in rules)
        }
    }
}
