package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class ProjectDirectoryReturnTest {
    private fun folder(path: String) = ProjectFile(path, null, directory = true)
    private fun folders(count: Int) = (1..count).map { folder("d" + it.toString().padStart(3, '0')) }
    private val reads = mutableListOf<String>()

    private fun List<ProjectFile>.read(
        count: Int, current: ProjectFilePage = ProjectFilePage(emptyList()), limit: Int = 96,
        onNextPage: () -> Unit = {}, toFile: (ProjectFile) -> ProjectFile? = { it },
    ) = readProjectDirectoryPages(count, current, limit, entries = { after ->
        reads += after
        asSequence().filter { it.path > after }.map { it.path to it }.constrainOnce()
    }, onNextPage = onNextPage) { _, file -> toFile(file) }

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
        val rows = folders(130)
        val page = rows.read(root.pages)
        assertEquals(listOf(""), reads)
        assertEquals(rows, page.files)
        assertEquals(105, root.indexIn(page.files, 1))
        assertNull(page.after)
        trail.arrived("")
        assertNull(trail.position(""))
        assertNull(ProjectDirectoryTrail().position(""))
    }

    @Test fun shortChangedAndEmptyPagesDoNotReuseStaleChildOrReadPastTheEnd() {
        val position = ProjectDirectoryPosition(5, 110, 7, "gone")
        val empty = emptyList<ProjectFile>().read(position.pages)
        assertEquals(0, position.indexIn(empty.files, 0))
        val rows = listOf(folder("a/only"))
        val short = rows.read(position.pages, onNextPage = { fail("Read past the end") })
        assertEquals(ProjectFilePage(rows), short)
        assertEquals(1, position.indexIn(short.files, 1))
        assertEquals(listOf("", ""), reads)
    }

    @Test fun fullPageOnlyHasACursorWhenAnotherEntryExists() {
        val rows = folders(96)
        assertEquals(ProjectFilePage(rows), rows.read(1))
        val page = folders(97).read(1) {
            assertNotEquals("Probed beyond the requested page", "d097", it.path)
            it
        }
        assertEquals(ProjectFilePage(rows, "d096"), page)
    }

    @Test fun oneListingRestoresTwoPagesAndLoadMoreStartsAfterTheLastScannedPath() {
        val rows = folders(193)
        var checks = 0
        val two = rows.read(2, onNextPage = { checks++ })
        assertEquals(1, checks)
        assertEquals(listOf(""), reads)
        assertEquals(ProjectFilePage(rows.take(192), "d192"), two)
        assertSame(two, rows.read(0, two))
        assertEquals(ProjectFilePage(rows), (rows + rows.last()).read(1, two))
        assertEquals(listOf("", "d192"), reads)
        assertEquals(ProjectFilePage(folders(288), "d288"), folders(289).read(1, two))
    }

    @Test fun emptyFilteredPageStillAdvancesAfter192ScannedEntries() {
        val rows = folders(193)
        fun matching(count: Int) = rows.read(count) { file -> file.takeIf { it == rows.last() } }
        assertEquals(ProjectFilePage(rows.take(192), "d192"), rows.read(1, limit = 192))
        assertEquals(ProjectFilePage(emptyList(), "d192"), matching(1))
        assertEquals(ProjectFilePage(listOf(rows.last())), matching(2))
    }

    @Test fun pathBudgetResetsWithoutDroppingTheFirstEntryOfTheNextPage() {
        val full = folders(60).map { folder(it.path.padEnd(199, 'x')) } // 60 × (199 + 1) = 12,000
        val rows = full + folder("z")
        assertEquals(ProjectFilePage(full, full.last().path), rows.read(1))
        assertEquals(ProjectFilePage(rows), rows.read(2))
        assertThrows(CancellationException::class.java) {
            rows.read(2, onNextPage = { throw CancellationException() })
        }
    }
}
