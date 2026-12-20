package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class ProjectDirectoryReturnTest {
    private fun folder(path: String) = ProjectFile(path, null, directory = true)

    @Test fun returnsThroughDeepAncestorsWithFreshEntriesAndStableRow() {
        val trail = ProjectDirectoryTrail()
        val root = ProjectDirectoryPosition(2, 105, 12, "d105")
        trail.descend("", root)
        trail.arrived("d107")
        val nested = ProjectDirectoryPosition(3, 200, 8, "d107/n200")
        trail.descend("d107", nested)
        trail.arrived("d107/n201")
        assertEquals(nested, trail.position("d107"))
        trail.arrived("d107")
        assertNull(trail.position("d107"))
        assertEquals(root, trail.position(""))
        val rows = (1..130).map { folder("d%03d".format(it)) }
        val reads = mutableListOf<String>()
        val page = readProjectDirectoryPages("", root.pages) { path, after ->
            assertEquals("", path)
            reads.add(after)
            if (after.isEmpty()) ProjectFilePage(rows.take(96), rows[95].path)
            else ProjectFilePage(rows.drop(96))
        }
        assertEquals(listOf("", "d096"), reads)
        assertEquals(105, root.indexIn(page.files, 1))
        assertNull(page.after)
        trail.arrived("")
        assertNull(trail.position(""))
        assertNull(ProjectDirectoryTrail().position(""))
    }

    @Test fun shortChangedAndEmptyPagesDoNotReuseStaleChildOrReadPastTheEnd() {
        val calls = mutableListOf<String>()
        val position = ProjectDirectoryPosition(5, 110, 7, "gone")
        val empty = readProjectDirectoryPages("a", position.pages) { _, cursor ->
            calls.add(cursor); ProjectFilePage(emptyList())
        }
        assertEquals(listOf(""), calls)
        assertEquals(0, position.indexIn(empty.files, 0))
        val rows = listOf(folder("a/only"))
        assertEquals(1, position.indexIn(rows, 1))
        val window = readProjectDirectoryPages("a", 2) { _, cursor ->
            if (cursor.isEmpty()) ProjectFilePage(emptyList(), "a/ignored") else ProjectFilePage(rows)
        }
        assertEquals(rows, window.files)
    }

    @Test fun boundsRestoreToRequestedWindowAndPreservesLoadMoreCursor() {
        val calls = mutableListOf<String>()
        val list = { _: String, cursor: String ->
            calls += cursor
            val next = if (cursor.isEmpty()) "1" else (cursor.toInt() + 1).toString()
            ProjectFilePage(listOf(folder(next)), next)
        }
        val two = readProjectDirectoryPages("", 2, list = list)
        assertEquals(listOf("", "1"), calls)
        assertEquals("2", two.after)
        assertEquals(listOf("1", "2", "3"), readProjectDirectoryPages("", 1, two, list).files.map { it.path })
        assertEquals(listOf("", "1", "2"), calls)
        assertEquals(two, readProjectDirectoryPages("", 0, two, list))
    }
}
