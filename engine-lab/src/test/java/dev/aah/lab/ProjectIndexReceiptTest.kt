package dev.aah.lab

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ProjectIndexReceiptTest {
    private fun cursor(text: String): String = text.substringAfterLast(" and after=").removeSuffix("]")
    private fun withinBudget(text: String) =
        assertTrue(JsonPrimitive(text).toString().toByteArray().size - 2 <= 12 * 1024)

    @Test fun directoryCursorResumesAfterTheLastCompleteFilename() {
        val files = (1..190).map { ProjectFile("目录/第${it.toString().padStart(4, '0')}份${"登记".repeat(24)}.md", 42L) }
        val parent = ProjectFilePage(files, "目录/跳过.dat")
        val direct = parent.fileListReceipt("*.md", false)
        assertTrue(direct.endsWith("after=目录/跳过.dat]"))
        assertEquals(files.map { it.path }, direct.lines().dropLast(1))
        var page = parent
        val read = mutableListOf<String>()
        do {
            val text = page.fileListReceipt("*.md", true)
            withinBudget(text)
            val rows = text.lines().dropLast(1)
            assertTrue(rows.isNotEmpty())
            read += rows
            val after = cursor(text)
            if (read.size == files.size) {
                assertEquals(parent.after, after)
                break
            }
            assertEquals(rows.last(), after)
            page = ProjectFilePage(files.drop(read.size), parent.after)
        } while (read.size < files.size)
        assertEquals(files.map { it.path }, read)
    }

    @Test fun searchCursorResumesAtTheFirstOmittedHitAndRegexSkipsAreNotDoubleCounted() {
        val path = "src/${"中文索引/".repeat(35)}样例.txt"
        val lines = buildList {
            repeat(40) { i ->
                if (i % 7 == 0) add("未".repeat(17_000))
                add("命中${"说明".repeat(70)}$i")
            }
        }
        val data = lines.joinToString("\n").toByteArray()
        var continuation: ProjectSearchCursor? = null
        val numbers = mutableListOf<Int>()
        var skipped = 0
        do {
            val search = ProjectTextSearch("命中", regex = true)
            val next = ProjectTextReader(data.inputStream()).use { search.scan(path, it, continuation) }
            val page = ProjectSearchPage(search.matches, next, search.skippedLongLines)
            val text = page.searchReceipt(true)
            withinBudget(text)
            text.lineSequence().filter { it.startsWith("$path:") }.forEach {
                numbers += it.substringAfter("$path:").substringBefore(' ').toInt()
            }
            Regex("""Regex search skipped (\d+) lines""").find(text)?.let { skipped += it.groupValues[1].toInt() }
            continuation = if (text.endsWith("]") && "[Continues." in text)
                ProjectSearchCursor.decode(cursor(text)) else null
        } while (continuation != null)
        assertEquals(lines.mapIndexedNotNull { i, s -> if (s.startsWith("命中")) i+1 else null }, numbers)
        assertEquals(lines.count { !it.startsWith("命中") }, skipped)
    }

    @Test fun smallAndEmptyStoragePagesAndTheirOriginalCursorsAreUnchanged() {
        for (page in listOf(ProjectFilePage(emptyList(), "a"), ProjectFilePage(emptyList()),
                ProjectFilePage(listOf(ProjectFile("说明.md", 0))))) {
            assertEquals(page.fileListReceipt("*", false), page.fileListReceipt("*", true))
        }
        val resume = ProjectSearchCursor("notes.md", ProjectTextPosition(9, 300), matchedLine = true)
        for (page in listOf(ProjectSearchPage(emptyList(), resume, skippedLongLines = 2),
                ProjectSearchPage(emptyList(), null), ProjectSearchPage(listOf(ProjectTextMatch("notes.md", 12, "ok", 90)), resume))) {
            assertEquals(page.searchReceipt(false), page.searchReceipt(true))
        }
    }
}
