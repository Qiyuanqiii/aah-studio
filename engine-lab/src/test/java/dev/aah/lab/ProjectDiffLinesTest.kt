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
        val inputs = listOf("x\r", "x\r\n", "x\n", "x")
        assertEquals(4, inputs.map { ProjectDiffLines(it).displayLine(0) }.distinct().size)
        for (a in inputs) for (b in inputs) assertEquals(a == b, LineDiff(a, b).edits.isEmpty())
        assertEquals(0, ProjectDiffLines("").size())
        val emptyLines = ProjectDiffLines("\r\r\n\n")
        assertEquals(3, emptyLines.size())
        assertEquals(listOf("␍", "␍␊", ""), (0 until emptyLines.size()).map(emptyLines::displayLine))
        assertEquals("x ⟨无行尾换行⟩", ProjectDiffLines("x").displayLine(0))
    }
}
