package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class StudioAcceptanceActionsTest {
    private fun oneStep(step: JsonObject) = buildJsonObject { put("steps", JsonArray(listOf(step))) }

    private fun sequence(count: Int) = buildJsonObject {
        put("steps", JsonArray(List(count) { buildJsonObject { put("tap_label", "Next"); put("expected_text", "Done") } }))
    }

    @Test fun legacySingleStepEqualsOneStepSequence() {
        val legacy = buildJsonObject { put("tap_label", "Count: 0"); put("expected_text", "Count: 1") }
        assertEquals(listOf(UiStep(tap = "Count: 0", expected = "Count: 1")), uiSteps(legacy))
        assertEquals(uiSteps(legacy), uiSteps(oneStep(legacy)))
        assertThrows(IllegalArgumentException::class.java) { uiSteps(JsonObject(legacy + oneStep(legacy))) }
    }

    @Test fun parsesLongPressScrollAndInputSteps() {
        val parsed = uiSteps(buildJsonObject {
            put("steps", JsonArray(listOf(
                buildJsonObject { put("action", "long_press"); put("tap_label", "Item 1"); put("expected_text", "Menu") },
                buildJsonObject { put("action", "scroll"); put("scroll_direction", "backward"); put("expected_text", "Top") },
                buildJsonObject {
                    put("action", "scroll"); put("scroll_direction", "forward")
                    put("tap_label", "List"); put("expected_text", "Item 9")
                },
                buildJsonObject {
                    put("action", "input"); put("tap_label", "Email")
                    put("input_text", "a@b.c"); put("expected_text", "Saved")
                },
            )))
        })
        assertEquals(UiStep(UiAction.LONG_PRESS, "Item 1", "Menu"), parsed[0])
        assertEquals(UiStep(UiAction.SCROLL, "", "Top", scroll = UiScroll.BACKWARD), parsed[1])
        assertEquals(UiStep(UiAction.SCROLL, "List", "Item 9", scroll = UiScroll.FORWARD), parsed[2])
        assertEquals(UiStep(UiAction.INPUT, "Email", "Saved", "a@b.c"), parsed[3])
    }

    @Test fun rejectsUnknownActionDirectionAndMismatchedFields() {
        for (step in listOf(
            buildJsonObject { put("action", "swipe"); put("tap_label", "Item"); put("expected_text", "Done") },
            buildJsonObject { put("action", "scroll"); put("scroll_direction", "down"); put("expected_text", "Done") },
            buildJsonObject { put("action", "scroll"); put("expected_text", "Done") },
            buildJsonObject { put("action", "input"); put("tap_label", "Email"); put("expected_text", "Done") },
            buildJsonObject { put("tap_label", "Item"); put("expected_text", "Done"); put("input_text", "x") },
            buildJsonObject { put("tap_label", "Item"); put("expected_text", "Done"); put("scroll_direction", "forward") },
            buildJsonObject { put("tap_label", "Item"); put("expected_text", "Done"); put("tap_lable", "Item") },
        )) assertThrows(IllegalArgumentException::class.java) { uiSteps(oneStep(step)) }
    }

    @Test fun rejectsMissingBlankOversizedAndNonStringValues() {
        assertThrows(IllegalArgumentException::class.java) { uiSteps(buildJsonObject { put("expected_text", "Done") }) }
        assertThrows(IllegalArgumentException::class.java) { uiSteps(buildJsonObject { put("tap_label", "Item") }) }
        assertThrows(IllegalArgumentException::class.java) {
            uiSteps(buildJsonObject { put("tap_label", 7); put("expected_text", "Done") })
        }
        for (value in listOf("", " ", "x".repeat(161), "Count\u0000: 0", "Count\n0")) {
            assertThrows(IllegalArgumentException::class.java) {
                uiSteps(buildJsonObject { put("tap_label", value); put("expected_text", "Done") })
            }
        }
    }

    @Test fun enforcesRaisedStepLimit() {
        assertEquals(uiStepLimit, uiSteps(sequence(uiStepLimit)).size)
        assertThrows(IllegalArgumentException::class.java) { uiSteps(sequence(uiStepLimit + 1)) }
        assertEquals(emptyList<UiStep>(), uiSteps(buildJsonObject { }))
    }

    @Test fun interceptsDangerousLabelsBeforeAnyAction() {
        requireSafeUiSteps(uiSteps(buildJsonObject { put("tap_label", "Add item"); put("expected_text", "Added") }))
        for (label in listOf("Delete", "删除", "确认", "OK", "Purchase now")) {
            val steps = uiSteps(buildJsonObject { put("tap_label", label); put("expected_text", "Done") })
            assertThrows(ToolApprovalDenied::class.java) { requireSafeUiSteps(steps) }
        }
    }

    @Test fun stageDescriptionOmitsTypedText() {
        val step = uiSteps(buildJsonObject {
            put("action", "input"); put("tap_label", "Email")
            put("input_text", "secret-value"); put("expected_text", "Saved")
        }).single()
        assertEquals("输入 Email", step.describe())
        assertFalse(step.describe().contains("secret-value"))
    }

    @Test fun schemaAdvertisesEveryStepKind() {
        val properties = uiStepSchema.getValue("properties").jsonObject
        assertEquals(setOf("action", "tap_label", "expected_text", "input_text", "scroll_direction"), properties.keys)
        assertEquals(JsonArray(UiAction.entries.map { JsonPrimitive(it.wire) }),
            properties.getValue("action").jsonObject.getValue("enum"))
        assertEquals(JsonArray(UiScroll.entries.map { JsonPrimitive(it.wire) }),
            properties.getValue("scroll_direction").jsonObject.getValue("enum"))
        assertEquals(listOf("expected_text"), uiStepSchema.getValue("required").jsonArray.map { it.jsonPrimitive.content })
    }
}
