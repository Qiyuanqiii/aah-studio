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
        assertThrows(PromptFileError::class.java) { exportPrompts(List(501) { template }) }
        val large = template.copy(body = "字".repeat(EngineSession.MAX_TASK_TEXT))
        assertThrows(PromptFileError::class.java) { exportPrompts(List(60) { large }) }
        assertThrows(PromptFileError::class.java) { exportPrompts(listOf(large.copy(body = large.body + "!"))) }
    }
}
