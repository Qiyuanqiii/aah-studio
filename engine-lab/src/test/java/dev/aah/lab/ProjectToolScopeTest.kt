package dev.aah.lab

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectToolScopeTest {
    @Test fun onlyNewProjectTasksCanCreateAWorkspaceChild() {
        for (mode in TaskMode.entries) {
            val tools = EngineSession.toolNames(mode)
            if (mode == TaskMode.NEW_PROJECT) {
                assertTrue("create_project" in tools)
                assertFalse("initialize_project" in tools)
            } else {
                assertFalse("create_project" in tools)
            }
            if (mode == TaskMode.PROJECT) assertTrue("initialize_project" in tools)
        }
    }
}
