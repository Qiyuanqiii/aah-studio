package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectedDocumentTest {
    @Test fun documentModeExposesOnlyTheSelectedDocument() {
        val readOnlyTools = setOf("read_document", "find_document_text")
        assertEquals(readOnlyTools, EngineSession.toolNames(TaskMode.DOCUMENT))
        assertTrue(EngineSession.toolNames(TaskMode.CODE).intersect(readOnlyTools).isEmpty())
        assertTrue(EngineSession.toolNames(TaskMode.DEVICE).intersect(readOnlyTools).isEmpty())
    }

    @Test fun explicitlyAttachedTextUsesDocumentPagingAndSearch() {
        val reports = mutableListOf<String>()
        val firstPage = "x".repeat(12 * 1024)
        val secondPage = "第二页😀\n"
        val document = SelectedDocument.fromText(firstPage + secondPage) { reports.add(it) }

        assertFalse(document.hasReadContent)
        assertEquals("Page 2 of 2\n$secondPage", document.readDocument(2))
        assertTrue(document.hasReadContent)
        assertTrue(document.readDocument(-1).endsWith(secondPage))
        assertTrue(document.findDocumentText("第二页").startsWith("Matches: 1\nPage 2: "))
        assertEquals(listOf("读取第 2 页 · Page 2 of 2", "读取末尾 · Tail (pages 1–2)", "搜索所选文件 · Matches: 1"), reports)
    }
}
