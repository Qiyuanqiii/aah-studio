package dev.aah.lab

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioLibrarySearchTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun resultsFollowTheMatchedArchiveAcrossClockChangesAndTiedDates() {
        val dir = temp.newFolder("library")
        val library = StudioLibrary(dir)
        fun archive(
            project: String, file: String? = "index.html", date: Long = 2000, legacy: Boolean = false,
        ): StudioVersion {
            val source = if (file == null) SourceInput(mapOf("src/receipt.html" to "backup")) else null
            val outputs = file?.let { mapOf(it to project) }.orEmpty()
            val saved = library.save(project, project, null, source, texts = outputs)
            val indexed = saved.copy(date = date, archiveOrder = if (legacy) null else saved.archiveOrder)
            dir.resolve(saved.id).resolve("version.json").writeText(indexed.json().toString())
            return indexed
        }
        val older = archive("legacy-a", date = 3000, legacy = true)
        val newer = archive("legacy-b", date = 4000, legacy = true)
        val first = archive("a", "receipt.html")
        val second = archive("b", "receipt.html")
        val build = archive("a")
        val backup = archive("a", file = null)
        val latest = archive("c", date = 1000)
        val histories = StudioLibrary(dir).browse().versions.groupBy { it.project }.values

        assertEquals(listOf(latest, build, second, newer, older), matchingLibraryVersions(histories, ""))
        // Project A has a newer backup and build, but its matching delivery predates B's.
        assertEquals(listOf(second, first), matchingLibraryVersions(histories, "  ReCeIpT.HtMl  "))
        assertEquals(listOf(backup), matchingLibraryVersions(histories, "src/receipt.html"))
    }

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
