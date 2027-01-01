package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioPromptTransferTest {
    private val template = StudioSavedPrompt("local-only", "审查", "开发", "用 {{语言|中文}} 解释\n  \"差异\" 🌟", true)
    private fun read(bytes: ByteArray, current: List<StudioSavedPrompt> = emptyList()) =
        importPrompts(bytes.inputStream(), current)

    @Test fun portableRoundTripPreservesVariablesAndStarsButNotLocalIds() {
        val bytes = exportPrompts(listOf(template))
        assertFalse(bytes.decodeToString().contains(template.id))
        val restored = read(bytes).additions.single()
        assertNotEquals(template.id, restored.id)
        assertEquals(template, restored.copy(id = template.id))
        assertEquals(mapOf("语言" to "中文"), StudioPromptTemplate(restored.body).defaults)
    }

    @Test fun mixedLibraryCanExportEligiblePromptsWithoutChangingLocalEntries() {
        val limit = template.copy(id = "limit", title = "🚀".repeat(128), category = "类".repeat(80),
            body = template.body.padEnd(EngineSession.MAX_TASK_TEXT))
        val blocked = listOf(
            limit.copy(id = "title", title = limit.title + "!"),
            limit.copy(id = "category", category = limit.category + "!"),
            limit.copy(id = "body", body = limit.body + "!"),
            template.copy(id = "blank", body = " \t\n"),
        )
        val mixed = listOf(template) + blocked + limit
        val eligibility = promptExportEligibility(mixed)
        assertEquals(setOf(template.id, limit.id), eligibility.availableIds)
        assertEquals(mapOf(
            "title" to PromptTransferIssue.TITLE, "category" to PromptTransferIssue.CATEGORY,
            "body" to PromptTransferIssue.BODY, "blank" to PromptTransferIssue.BODY,
        ), eligibility.issues)
        assertTrue(promptExportEligibility(blocked).availableIds.isEmpty())
        assertThrows(PromptFileError::class.java) { exportPrompts(mixed) }

        val bytes = exportPrompts(mixed.filter { it.id in eligibility.availableIds })
        val saved = blocked + template.copy(starred = false)
        val local = decodeStudioPrompts(encodeStudioPrompts(saved))
        val plan = read(bytes, local)
        assertEquals(1, plan.skipped)
        assertEquals(limit, plan.additions.single().copy(id = limit.id))
        assertEquals(saved, local)
    }

    @Test fun escapedLegacySurrogatesOnlyBlockTheAffectedPrompts() {
        // These are valid UTF-8 JSON bytes on disk. The local reader accepts the
        // escapes; the resulting unpaired UTF-16 units cannot be exported as UTF-8.
        val raw = """
            [
              {"id":"healthy","title":"A\uD83D\uDE80","category":"\uD83C\uDF1F","body":"ok\n\uD83D\uDE80","starred":true},
              {"id":"title","title":"end\uD800","category":"","body":"ok","starred":false},
              {"id":"category","title":"ok","category":"\uDC00start","body":"ok","starred":false},
              {"id":"body","title":"ok","category":"","body":"x\uD800\uD801y","starred":false}
            ]
        """.trimIndent()
        val rows = decodeStudioPrompts(raw)
        val eligibility = promptExportEligibility(rows)
        assertEquals(setOf("healthy"), eligibility.availableIds)
        assertEquals(setOf("title", "category", "body"), eligibility.issues.keys)
        for (row in rows.filter { it.id in eligibility.issues }) {
            val failure = assertThrows(PromptFileError::class.java) { exportPrompts(listOf(row)) }
            assertEquals(PromptTransferIssue.ENCODING, failure.issue)
            assertEquals(failure.issue, eligibility.issues[row.id])
        }

        val healthy = rows.filter { it.id in eligibility.availableIds }
        val restored = read(exportPrompts(healthy)).additions.single()
        assertEquals(StudioSavedPrompt(restored.id, "A🚀", "🌟", "ok\n🚀", true), restored)
        assertEquals(decodeStudioPrompts(raw), rows)
    }

    @Test fun deduplicatesInsideFileAndAgainstLocalItemsEvenWhenStarChanges() {
        val file = exportPrompts(listOf(template, template.copy(starred = false)))
        assertEquals(1, read(file).skipped)
        val local = listOf(template.copy(starred = false))
        assertEquals(PromptImport(emptyList(), 2), read(file, local))
        assertFalse(local.single().starred)
    }

    @Test fun sameTitleWithDistinctBodyOrCategoryCanCoexistAndReimportIsIdempotent() {
        val local = listOf(template)
        val file = exportPrompts(listOf(template.copy(body = "另一段"), template.copy(category = "其他")))
        val plan = read(file, local)
        assertEquals(2, plan.additions.size)
        val combined = plan.additions + local
        assertEquals(3, combined.distinctBy { it.id }.size)
        assertEquals(PromptImport(emptyList(), 2), read(file, combined))
    }

    @Test fun rejectsMalformedFilesAndInvalidRowsAsAWhole() {
        val raw = exportPrompts(listOf(template, template.copy(title = "第二条"))).decodeToString()
        for (invalid in listOf("[", "{}", raw.replace("v1", "v2"), raw.replace("第二条", " "),
            raw.replace("true", "\"true\""), raw.replace("第二条", "字".repeat(257)))) {
            assertThrows(IllegalArgumentException::class.java) { read(invalid.encodeToByteArray()) }
        }
        assertThrows(java.nio.charset.CharacterCodingException::class.java) { read(byteArrayOf(-1)) }
        assertThrows(java.nio.charset.CharacterCodingException::class.java) {
            read(raw.replace("第二条", "\\ud800").encodeToByteArray())
        }
    }

    @Test fun rejectsOversizedInputOutputAndExcessiveItemCount() {
        assertThrows(PromptFileError::class.java) { read(ByteArray(2 * 1024 * 1024 + 1)) }
        val many = List(501) { template.copy(id = "id-$it", title = "Prompt $it") }
        assertEquals(501, promptExportEligibility(many).availableIds.size)
        assertEquals(500, read(exportPrompts(many.take(500))).additions.size)
        val tooMany = assertThrows(PromptFileError::class.java) { exportPrompts(many) }
        assertEquals(PromptTransferIssue.COUNT, tooMany.issue)
        val large = template.copy(body = "字".repeat(EngineSession.MAX_TASK_TEXT))
        val tooLarge = assertThrows(PromptFileError::class.java) { exportPrompts(List(60) { large }) }
        assertEquals(PromptTransferIssue.SIZE, tooLarge.issue)
        assertThrows(PromptFileError::class.java) { exportPrompts(listOf(large.copy(body = large.body + "!"))) }
    }
}
