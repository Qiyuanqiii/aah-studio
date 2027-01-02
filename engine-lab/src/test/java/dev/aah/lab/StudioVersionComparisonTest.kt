package dev.aah.lab

import dev.aah.lab.StudioSourceChange.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioVersionComparisonTest {
    @get:Rule val temp = TemporaryFolder()
    private val library by lazy { StudioLibrary(temp.newFolder("library")) }
    private fun save(source: SourceInput) = library.save("demo", "Demo", null, source)

    @Test fun fileGrowingPastTheSnapshotLimitIsUnavailableInEitherDirection() {
        val project = temp.newFolder("project")
        project.resolve("Main.kt").writeText("fun main() = Unit")
        val large = project.resolve("large.txt")
        large.writeText("archived text")
        save(SourceInput.read(project, emptyList()))
        large.writeText("x".repeat(1024 * 1024 + 1))
        save(SourceInput.read(project, emptyList()))

        val (partial, full) = library.list()
        assertEquals("archived text", library.file(full, large.name, true).readText())
        for ((comparison, expected) in listOf(
            compareVersionSources(partial, full) to CURRENT_UNAVAILABLE,
            compareVersionSources(full, partial) to OTHER_UNAVAILABLE,
        )) {
            assertTrue(comparison.incomplete)
            assertEquals(mapOf(large.name to expected), comparison.changes)
            assertFalse(comparison.changes.getValue(large.name).showDiff)
        }
    }

    @Test fun onlyTheMissingSideMustBeCompleteToConfirmAnAdditionOrDeletion() {
        val full = save(SourceInput(mapOf("old.txt" to "old", "shared.txt" to "before")))
        val omitted = List(100) { "src/skipped-$it.txt" } + "old.txt"
        val partial = save(SourceInput(mapOf("shared.txt" to "after", "empty.txt" to ""), omitted))
        assertFalse("old.txt" in partial.omitted) // The stored summary is truncated.

        val forward = compareVersionSources(partial, full).changes
        val reverse = compareVersionSources(full, partial).changes
        assertEquals(listOf("empty.txt" to ADDED, "old.txt" to CURRENT_UNAVAILABLE, "shared.txt" to MODIFIED),
            forward.toList())
        assertEquals(listOf("empty.txt" to DELETED, "old.txt" to OTHER_UNAVAILABLE, "shared.txt" to MODIFIED),
            reverse.toList())
        assertTrue(forward.getValue("empty.txt").showDiff)
        assertTrue(reverse.getValue("empty.txt").showDiff)
        assertTrue(forward.getValue("shared.txt").showDiff)
    }

    @Test fun equalVisibleFilesDoNotProveThatIncompleteSnapshotsAreIdentical() {
        val files = mapOf("Main.kt" to "same")
        val full = save(SourceInput(files))
        val partial = save(SourceInput(files, listOf("skipped.txt")))
        val visible = compareVersionSources(partial, full)
        assertTrue(visible.changes.isEmpty())
        assertTrue(visible.incomplete)
        val identical = compareVersionSources(save(SourceInput(files)), full)
        assertTrue(identical.changes.isEmpty())
        assertFalse(identical.incomplete)
    }
}
