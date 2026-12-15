package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StudioToolActionTest {
    private val choice = StudioProjectAction(StudioSymbol.Terminal, "运行工程脚本") { error("stale callback") }

    @Test fun closingSheetUsesTheLatestCallbackEvenIfItemsMoved() {
        var runs = 0
        val latest = choice.copy(run = { runs++ })
        val actions = listOf(choice.copy(symbol = StudioSymbol.Files), latest)
        actions.currentMenuAction(choice)?.invoke()
        assertEquals(1, runs)
    }

    @Test fun closingSheetRejectsDisabledRemovedRenamedAndAmbiguousChoices() {
        assertNull(listOf(choice.copy(enabled = false)).currentMenuAction(choice))
        assertNull(emptyList<StudioProjectAction>().currentMenuAction(choice))
        assertNull(listOf(choice.copy(label = "编译测试")).currentMenuAction(choice))
        assertNull(listOf(choice.copy(symbol = StudioSymbol.Play)).currentMenuAction(choice))
        assertNull(listOf(choice, choice.copy(enabled = false)).currentMenuAction(choice))
    }
}
