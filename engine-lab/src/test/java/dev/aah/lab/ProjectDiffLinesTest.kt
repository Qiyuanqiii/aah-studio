package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ProjectDiffLinesTest {
    @Test fun theArchiveAndChangeReviewUsePhysicalLineNumbersWithoutRewritingText() {
        val library = StudioLibrary(Files.createTempDirectory("aah-cr-versions").toFile())
        val path = "example.txt"
        fun save(text: String) = library.save("project", "project", null, SourceInput(mapOf(path to text)))
        for (prefix in listOf("\r", "\n", "\r\n")) for (changedTerminator in listOf("\r", "\n", "\r\n", "")) {
            val old = "首行$prefix\uD83D\uDE03$prefix" + "旧$changedTerminator"
            val new = old.replace("旧", "新")
            val before = save(old); val after = save(new)
            assertEquals(listOf(path), versionConflicts(before.source, after.source))
            val a = library.file(before, path, true).readText(); val b = library.file(after, path, true).readText()
            assertEquals(old, a); assertEquals(new, b)
            val diff = LineDiff(a, b)
            assertEquals(3, diff.before.size()); assertEquals(3, diff.after.size())
            val edit = diff.edits.single()
            assertEquals(listOf(2, 3, 2, 3), listOf(edit.beginA, edit.endA, edit.beginB, edit.endB))
        }
    }

    @Test fun differentTerminatorsAndUnterminatedLastLineCannotDisappear() {
        val endings = listOf("\r", "\r\n", "\n", "")
        val inputs = endings.map { "x$it" }
        assertEquals(endings.map { ProjectDiffLine("x", it) }, inputs.map { ProjectDiffLines(it).displayLine(0) })
        for (a in inputs) for (b in inputs) assertEquals(a == b, LineDiff(a, b).edits.isEmpty())
        assertEquals(0, ProjectDiffLines("").size())
        val emptyLines = ProjectDiffLines("\r\r\n\n")
        assertEquals(3, emptyLines.size())
        assertEquals(endings.take(3).map { ProjectDiffLine("", it) }, List(3, emptyLines::displayLine))
    }

    @Test fun literalEndMarkersStayInTheSourceText() {
        for ((ending, literal) in listOf("\r" to "␍", "\r\n" to "␍␊", "" to " ⟨无行尾换行⟩")) {
            val diff = LineDiff("x$ending", "x$literal\n")
            assertEquals(1, diff.edits.size)
            assertEquals(ProjectDiffLine("x", ending), diff.before.displayLine(0))
            assertEquals(ProjectDiffLine("x$literal", "\n"), diff.after.displayLine(0))
        }
    }

    @Test fun trailingWhitespaceKeepsItsOrderAndDoesNotChangeTheSource() {
        val text = " \t\r\n\t🚀\t \n\t🚀 \t\r \t\u00a0"
        val source = ProjectDiffLines(text)
        val lines = List(source.size(), source::displayLine)
        assertEquals(text, lines.joinToString("") { it.content + it.ending })
        assertEquals(listOf("·→", "→·", "·→", ""), lines.map { it.trailingPreview })
        assertEquals(listOf(1, 1, 1, 0), lines.map { it.trailingSpaces })
        assertEquals(listOf(1, 1, 1, 0), lines.map { it.trailingTabs })
        assertEquals(1, LineDiff("🚀 \t\n", "🚀\t \n").edits.size)
    }

    @Test fun longWhitespaceOnlyTruncatesThePreview() {
        val spaces = " ".repeat(8)
        val tabs = "\t".repeat(8)
        assertEquals("········→→→→→→→→", ProjectDiffLines(spaces + tabs).displayLine(0).trailingPreview)
        val text = "🚀" + spaces + " \t ".repeat(40_000) + tabs + "\r\n"
        val line = ProjectDiffLines(text).displayLine(0)
        assertEquals(text, line.content + line.ending)
        assertEquals(80_008, line.trailingSpaces)
        assertEquals(40_008, line.trailingTabs)
        assertEquals("········…→→→→→→→→", line.trailingPreview)
    }
}
