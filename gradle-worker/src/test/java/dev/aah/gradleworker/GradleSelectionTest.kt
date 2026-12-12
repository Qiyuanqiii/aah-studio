package dev.aah.gradleworker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GradleSelectionTest {
    @Test fun scopesTheFilterToTheSelectedTestTask() {
        val filter = "dev.aah.CounterTest"
        val selection = GradleSelection(listOf(":core:test", ":app:assembleDebug"), filter)
        assertEquals(listOf(":core:test"), selection.testTasks)
        assertEquals(listOf(":core:test", "--tests", filter, ":app:assembleDebug"), selection.arguments())
    }

    @Test fun listsAllTasksAndRejectsUntrustedArguments() {
        assertEquals(listOf("tasks", "--all"), GradleSelection(emptyList(), listTasks = true).arguments())
        assertThrows(IllegalArgumentException::class.java) { GradleSelection(listOf("--init-script")) }
        assertThrows(IllegalArgumentException::class.java) { GradleSelection(listOf(":core:test"), "--scan") }
        assertThrows(IllegalArgumentException::class.java) { GradleSelection(listOf(":core:test"), listTasks = true) }
    }
}
