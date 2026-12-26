package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioPromptLibraryTest {
    private val first = StudioSavedPrompt("a", "修复", "开发", "检查 \"Gradle\"\n保留缩进\n  代码 🚀")
    private val second = first.copy(id = "b", category = "调试", starred = true)
    private val saved = listOf(first, second)

    @Test fun roundTripPreservesContentAndEmptyLibrary() {
        assertEquals(saved, decodeStudioPrompts(encodeStudioPrompts(saved)))
        assertEquals(emptyList<StudioSavedPrompt>(), decodeStudioPrompts(encodeStudioPrompts(emptyList())))
        assertEquals(starterPrompts, decodeStudioPrompts(encodeStudioPrompts(starterPrompts)))
    }

    @Test fun rejectsInvalidOrDuplicateEntriesRatherThanOverwriting() {
        assertThrows(IllegalArgumentException::class.java) { decodeStudioPrompts("[") }
        assertThrows(IllegalArgumentException::class.java) { decodeStudioPrompts(encodeStudioPrompts(listOf(first, first))) }
    }

    @Test fun combinesStarCategoryAndTextFilters() {
        assertEquals(listOf(second, first), saved.matchingPrompts(" gradle ", null, false))
        assertEquals(listOf(second), saved.matchingPrompts("修复", "调试", true))
        assertEquals(listOf(first), saved.matchingPrompts("开发", null, false))
        assertTrue(saved.matchingPrompts("", "开发", true).isEmpty())
        assertTrue(saved.matchingPrompts("未匹配", null, false).isEmpty())
    }

    @Test fun appendingPreservesDraftAndNeverTruncates() {
        assertEquals(first.body, appendStudioPrompt("", first.body))
        assertEquals("草稿  \n内容", appendStudioPrompt("草稿  ", "内容"))
        assertEquals("草稿\n内容", appendStudioPrompt("草稿\n", "内容"))
        val full = "a".repeat(EngineSession.MAX_TASK_TEXT)
        assertEquals(full, appendStudioPrompt("", full))
        assertNull(appendStudioPrompt("x", full))
    }
}
