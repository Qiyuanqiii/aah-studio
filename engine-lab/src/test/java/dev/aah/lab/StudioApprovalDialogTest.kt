package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioApprovalDialogTest {
    private fun step(build: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject(build)

    @Test fun gitReviewOnlyPreselectsEligibleStagedVersionsAndRedactsWithoutTruncatingPaths() {
        val args = buildJsonObject {
            put("message", "Review sk-private")
            put("author_name", "Test")
            put("author_email", "test@example.com")
        }
        val longPath = "dir/".repeat(50) + "last.kt"
        val plan = GitCommitPlan(GitCommitSnapshot("repo", "refs/heads/main", null, "metadata",
            GitCommitRequest.from(args).digest, listOf(
                GitCommitFile("source.kt", GitCommitChange.ADD, GitCommitChange.ADD, "hash", false, true, false),
                GitCommitFile(longPath, null, GitCommitChange.ADD, "hash", true, true, false),
                GitCommitFile(".env", GitCommitChange.DELETE, null, null, false, false, true),
                GitCommitFile("sk-private/\u202efile.kt", null, GitCommitChange.ADD, "hash", true, true, false),
            )))
        val prompt = plan.approval("Example", args) { redactTaskText(it) }
        val review = requireNotNull(prompt.gitCommit)
        assertEquals(mapOf("source.kt" to GitCommitSource.STAGED), review.staged)
        assertEquals(3, review.available)
        assertEquals(longPath, review.paths[1])
        assertEquals("[credential]/\\u202efile.kt", review.paths.last())
        assertTrue(prompt.details.any { it.contains("main") })
        assertTrue(prompt.details.any { it.contains("首次提交") })
        assertFalse(prompt.details.any { it.contains("sk-private") })
        val altered = JsonObject(args + ("message" to kotlinx.serialization.json.JsonPrimitive("Another")))
        assertThrows(ToolApprovalDenied::class.java) { plan.approval("Example", altered) { it } }
    }

    @Test fun namesTheActionKindAndDirectionOfEveryStep() {
        assertEquals("点击 Count: 0 → Count: 1", uiStepApprovalText(step {
            put("tap_label", "Count: 0"); put("expected_text", "Count: 1")
        }))
        assertEquals("长按 Item 1 → Menu", uiStepApprovalText(step {
            put("action", "long_press"); put("tap_label", "Item 1"); put("expected_text", "Menu")
        }))
        assertEquals("向前滚动 List → Item 9", uiStepApprovalText(step {
            put("action", "scroll"); put("scroll_direction", "forward")
            put("tap_label", "List"); put("expected_text", "Item 9")
        }))
        assertEquals("向后滚动 → Top", uiStepApprovalText(step {
            put("action", "scroll"); put("scroll_direction", "backward"); put("expected_text", "Top")
        }))
    }

    @Test fun unlabeledScrollNeverPrintsNull() {
        val text = uiStepApprovalText(step {
            put("action", "scroll"); put("scroll_direction", "forward")
            put("tap_label", " "); put("expected_text", "Top")
        })
        assertEquals("向前滚动 → Top", text)
        assertFalse(text.contains("null"))
    }

    @Test fun showsTypedTextToTheApproverAndKeepsItOutOfStageDescriptions() {
        val args = buildJsonObject {
            put("steps", JsonArray(listOf(step {
                put("action", "input"); put("tap_label", "Email")
                put("input_text", "secret-value"); put("expected_text", "Saved")
            })))
        }
        assertEquals("输入 Email 「secret-value」 → Saved",
            uiStepApprovalText(args.getValue("steps").jsonArray.single().jsonObject))
        assertEquals("输入 Email", uiSteps(args).single().describe())
        assertFalse(uiSteps(args).single().describe().contains("secret-value"))
    }

    @Test fun longStepPreviewsKeepEveryFieldAndApplyRedactionIndividually() {
        val label = "a".repeat(160)
        val input = "b".repeat(154) + "hidden"
        val expected = "c".repeat(160)
        val preview = uiStepApprovalText(step {
            put("action", "input"); put("tap_label", label); put("input_text", input); put("expected_text", expected)
        }) { it.take(160).replace("hidden", "***") }
        assertEquals("输入 $label 「${input.take(154)}***」 → $expected", preview)
    }

    @Test fun unknownActionIsNeverShownAsATap() {
        val unknown = step { put("action", "swipe"); put("tap_label", "Item"); put("expected_text", "Done") }
        val text = uiStepApprovalText(unknown)
        // The label may stay as context, but the action itself must lead with its own name marked unknown,
        // so no wording of a known step kind can ever be read out of it.
        assertTrue(text.startsWith("未知动作 swipe"))
        assertFalse(text.contains("点击"))
        assertTrue(text.endsWith("→ Done"))
        assertThrows(IllegalArgumentException::class.java) {
            uiSteps(buildJsonObject { put("steps", JsonArray(listOf(unknown))) })
        }
    }

    @Test fun toleratesStepsTheParserRejectsLater() {
        assertEquals("滚动", uiStepApprovalText(step { put("action", "scroll") }))
        assertEquals("点击", uiStepApprovalText(step { }))
    }
}
