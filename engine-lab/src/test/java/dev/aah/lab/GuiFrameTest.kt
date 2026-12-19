package dev.aah.lab

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GuiFrameTest {
    @Test fun intermediateReceiptDoesNotSatisfyFinalGoal() {
        val initial = GuiFrame(7, listOf(label("0.0", "Count: 0")))
        val halfway = GuiFrame(7, listOf(label("0.0", "Count: 2")))
        val final = GuiFrame(7, listOf(label("0.0", "Count: 4")))
        halfway.verifyTransitionFrom(initial, "Count: 2")
        assertThrows(IllegalStateException::class.java) { halfway.verifyTransitionFrom(initial, "Count: 4") }
        final.verifyTransitionFrom(halfway, "Count: 4")
        assertThrows(IllegalStateException::class.java) { final.copy(window = 8).verifyTransitionFrom(halfway, "Count: 4") }
    }

    @Test fun selectsOneExactClickableLabel() {
        val frame = GuiFrame(7, listOf(label("0.0", "Count: 0"), label("0.1", "Count: 10")))
        assertEquals(0, frame.clickTarget(frame, "Count: 0"))
        assertThrows(IllegalStateException::class.java) { frame.clickTarget(frame, "Count:") }
    }

    @Test fun rejectsDuplicateAndReadOnlyTargets() {
        val duplicate = GuiFrame(7, listOf(label("0.0", "Count: 0"), label("0.1", "Count: 0", false)))
        assertThrows(IllegalStateException::class.java) { duplicate.clickTarget(duplicate, "Count: 0") }
        val readOnly = GuiFrame(7, listOf(label("0.1", "Count: 0", false)))
        assertThrows(IllegalStateException::class.java) { readOnly.clickTarget(readOnly, "Count: 0") }
    }

    @Test fun recognizesComposeButtonWithSeparateDescriptionAndText() {
        val button = GuiNode("0.9", "android.view.View", "[100,50][200,100]", null, null, true)
        val description = button.copy(path = "0.9.0", description = "START", clickable = false)
        val text = label("0.9.1", "START", false).copy(bounds = "[120,65][175,85]")
        val frame = GuiFrame(7, listOf(button, description, text))
        assertEquals(0, frame.clickTarget(frame, "START"))
        for (nodes in listOf(
            listOf(button, text),
            listOf(button, description, text.copy(path = "0.10.0")),
            listOf(button.copy(description = "Other action"), description, text),
            listOf(button.copy(bounds = "[0,0][400,250]"), description, text),
            listOf(button, description, text, label("0.1", "START")),
        )) {
            val ambiguous = frame.copy(nodes = nodes)
            assertThrows(IllegalStateException::class.java) { ambiguous.clickTarget(ambiguous, "START") }
        }
    }

    @Test fun rejectsAWindowOrControlChangedAfterObservation() {
        val frame = GuiFrame(7, listOf(label("0.0", "Count: 0")))
        for (fresh in listOf(frame.copy(window = 9), frame.copy(nodes = listOf(label("0.0", "Count: 2"))))) {
            assertThrows(IllegalStateException::class.java) { frame.clickTarget(fresh, "Count: 0") }
        }
    }

    @Test fun verifiesOneNewTextOnly() {
        val before = GuiFrame(7, listOf(label("0.0", "Count: 0")))
        val after = GuiFrame(7, listOf(label("0.0", "Count: 2")))
        assertThrows(IllegalArgumentException::class.java) { before.requireTextAbsent("Count: 0") }
        before.requireTextAbsent("Count: 2")
        assertFalse(before.hasUniqueText("Count: 2"))
        assertTrue(after.hasUniqueText("Count: 2"))
        val duplicate = after.copy(nodes = after.nodes + label("0.1", "Count: 2"))
        assertThrows(IllegalStateException::class.java) { duplicate.hasUniqueText("Count: 2") }
    }

    @Test fun longPressCanUseALongClickOnlyTargetAndWillNotFallBackToTap() {
        val node = label("0.0", "Item", clickable = false).copy(longClickable = true)
        val frame = GuiFrame(7, listOf(node))
        val step = UiStep(UiAction.LONG_PRESS, "Item", "Menu")
        assertEquals(0, frame.target(step))
        assertThrows(IllegalStateException::class.java) { frame.target(step.copy(action = UiAction.TAP)) }
        assertThrows(IllegalStateException::class.java) { GuiFrame(7, listOf(label("0.0", "Item"))).target(step) }
    }

    @Test fun actionableFieldsAndScrollDirectionsAreSnapshotBoundAndPrivate() {
        val field = GuiNode("0.0", "EditText", "rect", null, null, false, inputLabels = setOf("Name"))
        val list = label("0.1", "Recipes", false).copy(scrolls = setOf(UiScroll.FORWARD))
        val frame = GuiFrame(7, listOf(field, list))
        val type = UiStep(UiAction.INPUT, "Name", "Ready", "fixture")
        val scroll = UiStep(UiAction.SCROLL, "Recipes", "More")
        assertEquals(0, frame.target(type))
        assertEquals(1, frame.target(scroll))
        assertFalse("Name" in frame.observation("snapshot"))
        assertThrows(IllegalStateException::class.java) { frame.target(scroll.copy(scroll = UiScroll.BACKWARD)) }
        val changed = frame.copy(nodes = listOf(field.copy(inputLabels = emptySet()), list))
        assertFalse(changed == frame)
        assertThrows(IllegalStateException::class.java) { changed.target(type) }
        val ambiguous = frame.copy(nodes = frame.nodes + field.copy(path = "0.2"))
        assertThrows(IllegalStateException::class.java) { ambiguous.target(type) }
    }

    @Test fun serializesLabelsAsData() {
        val text = "Count: 0 \"\n{}"
        val frame = GuiFrame(7, listOf(label("0.0", text)))
        val payload = Json.parseToJsonElement(frame.observation("token")).jsonObject
        assertEquals("token", payload.getValue("snapshot").jsonPrimitive.content)
        val node = payload.getValue("nodes").jsonArray.single().jsonObject
        assertEquals(text, node.getValue("text").jsonPrimitive.content)
    }

    private fun label(path: String, text: String, clickable: Boolean = true) =
        GuiNode(path, "android.widget.Button", "[0,0][1,1]", text, null, clickable)
}
