package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioQuestionSelectionTest {
    @Test fun traversingOrSelectingAChoiceCannotSubmitTheOtherDraft() {
        for (index in listOf(null, -1, 3)) {
            val state = StudioQuestionSelection(2, index, "之前的草稿", false)
            assertFalse(state.canSubmit)
            assertEquals("", state.freeAnswer)
        }
        val preset = StudioQuestionSelection(2, 1, "之前的草稿", true)
        assertTrue(preset.canSubmit)
        assertFalse(preset.custom)
        assertFalse(preset.invalid)
        assertEquals(1, preset.choiceIndex)
        assertEquals("", preset.freeAnswer)
    }

    @Test fun customAnswerNeverBecomesAnAgentOptionIndex() {
        for (count in 0..4) {
            val answer = StudioQuestionSelection(count, count, "自定义内容", false)
            assertTrue(answer.custom)
            assertTrue(answer.canSubmit)
            assertNull(answer.choiceIndex)
            assertEquals("自定义内容", answer.freeAnswer)
        }
    }

    @Test fun rejectedPasteCannotSendThePreviousText() {
        assertFalse(StudioQuestionSelection(0, 0, "   ", false).canSubmit)
        for (state in listOf(
            StudioQuestionSelection(1, 1, "previous", true),
            StudioQuestionSelection(1, 1, "bad\u0000input", false),
            StudioQuestionSelection(1, 1, "a".repeat(STUDIO_AGENT_ANSWER_LIMIT + 1), false),
        )) {
            assertTrue(state.invalid)
            assertFalse(state.canSubmit)
            assertEquals("", state.freeAnswer)
        }
        assertTrue(StudioQuestionSelection(1, 1, "a".repeat(STUDIO_AGENT_ANSWER_LIMIT), false).canSubmit)
    }
}
