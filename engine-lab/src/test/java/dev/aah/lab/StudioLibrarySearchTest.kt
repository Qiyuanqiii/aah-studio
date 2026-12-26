package dev.aah.lab

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioLibrarySearchTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun sourceAndBackupPathsOpenTheirActualArchivedVersion() {
        val dir = temp.newFolder("library")
        val library = StudioLibrary(dir)
        val first = library.save("counter", "Counter", null,
            SourceInput(mapOf("src/收据.kt" to "old contents", "src/shared.kt" to "old")),
            texts = mapOf("docs/receipt.html" to "old page"), packageName = "example.counter")
        val build = library.save("counter", "Counter", null,
            SourceInput(mapOf("src/Main.kt" to "current")), texts = mapOf("docs/index.html" to "current page"),
            packageName = "example.counter")
        val backup = library.save("counter", "Counter", null,
            SourceInput(mapOf("src/仅备份.txt" to "notes", "src/shared.kt" to "new", "src/docs/receipt.html" to "source copy"),
                omitted = listOf("not-saved.txt")))
        val reopened = StudioLibrary(dir)
        val entries = reopened.list().associateBy { it.id }
        val history = listOf(backup, build, first).map { entries.getValue(it.id) }
        fun matched(query: String) = matchingLibraryVersion(history, query)

        assertEquals(build.id, matched("")?.id)
        assertEquals(build.id, matched("COUNTER")?.id)
        assertEquals(build.id, matched("EXAMPLE.COUNTER")?.id)
        // Existing output hits keep precedence over a later source-path hit.
        assertEquals(first.id, matched("DoCs/ReCeIpT.HtMl")?.id)
        assertEquals(first.id, matched("src/收据.kt")?.id)
        assertEquals("old contents", reopened.file(matched("收据")!!, "src/收据.kt", true).readText())
        assertEquals(backup.id, matched("仅备份.txt")?.id)
        assertEquals(backup.id, matched("SHARED.KT")?.id)
        assertNull(matched("not-saved.txt"))
        assertNull(matched("old contents"))
    }

    @Test fun sourceOnlyProjectsRemainBrowsableAndSearchableByVersion() {
        val library = StudioLibrary(temp.newFolder("library"))
        val old = library.save("notes", "Notes", null, SourceInput(mapOf("docs/目录.md" to "one")))
        val latest = library.save("notes", "Notes", null, SourceInput(mapOf("docs/intro.md" to "two")))
        val history = listOf(latest, old)
        assertEquals(latest.id, matchingLibraryVersion(history, "")?.id)
        assertEquals(latest.id, matchingLibraryVersion(history, "notes")?.id)
        assertEquals(old.id, matchingLibraryVersion(history, "目录")?.id)
        assertNull(matchingLibraryVersion(history, "missing"))
        assertNull(matchingLibraryVersion(emptyList(), "a"))
    }
}
