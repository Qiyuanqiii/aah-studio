package dev.aah.lab

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Test

class StudioScrollReceiptTest {
    private fun envelope(rows: List<JsonObject>, observed: String, success: Boolean = true): JsonObject {
        val receipt = buildJsonObject {
            put("status", "VERIFIED")
            put("steps", JsonArray(rows))
            put("observed", observed)
        }
        return buildJsonObject {
            put("success", success)
            putJsonArray("contentItems") { add(buildJsonObject { put("type", "inputText"); put("text", receipt.toString()) }) }
        }
    }

    @Test fun verifiedScrollWithOrWithoutContainerLabelSurvivesTheTimeline() {
        for (limit in listOf(1, uiStepLimit)) for (named in listOf(false, true)) {
            val args = buildJsonObject {
                putJsonArray("steps") {
                    repeat(limit) { i -> add(buildJsonObject {
                        put("action", "scroll")
                        put("scroll_direction", "forward")
                        if (named) put("tap_label", "Chapters")
                        put("expected_text", "Page ${i + 1}")
                    }) }
                }
            }
            val container = GuiNode("0", "List", "0 0 80 80", "Chapters", null, false, scrolls = setOf(UiScroll.FORWARD))
            fun page(text: String) = GuiFrame(3, listOf(container,
                GuiNode("1", "Text", "0 0 30 30", text, null, false)))
            var before = page("Page 0")
            val rows = uiSteps(args).map { step ->
                assertEquals(0, before.target(step))
                val after = page(step.expected)
                after.verifyTransitionFrom(before, step.expected)
                before = after
                step.verifiedReceipt(step.expected)
            }
            val outcome = studioToolTimelineOutcome("verify_project_ui", envelope(rows, "Page $limit"))
            assertEquals("named=$named, steps=$limit", StudioTimelineState.PASSED, outcome.state)
        }
    }

    @Test fun missingEvidenceIsNotTurnedIntoAPassedScroll() {
        val expected = "Chapter two"
        val valid = UiStep(UiAction.SCROLL, expected = expected).verifiedReceipt(expected)
        fun row(vararg fields: Pair<String, JsonElement>) = JsonObject(valid + fields.toMap())
        val negatives = listOf(
            envelope(listOf(valid), expected, success = false),
            envelope(listOf(valid), "Different page"),
            envelope(List(uiStepLimit + 1) { valid }, expected),
            envelope(listOf(row("status" to JsonPrimitive("ACTION_SUBMITTED"))), expected),
            envelope(listOf(row("observed" to JsonPrimitive(""))), expected),
            envelope(listOf(row("clicked" to JsonPrimitive(""))), expected),
            envelope(listOf(JsonObject(valid - "action")), expected),
        ) + UiAction.entries.filterNot { it == UiAction.SCROLL }.map {
            envelope(listOf(row("action" to JsonPrimitive(it.wire))), expected)
        }
        for (result in negatives)
            assertEquals(StudioTimelineState.UNCONFIRMED, studioToolTimelineOutcome("verify_project_ui", result).state)
    }
}
