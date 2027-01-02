package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioSourceListingTest {
    private fun version(id: String, files: Map<String, String> = emptyMap(), omitted: String = "") =
        StudioVersion(id = id, project = "demo", name = id, change = "", session = "", date = 0L, previous = "",
            summary = "", files = emptyMap(), sizes = emptyMap(), source = files, omitted = omitted,
            packageName = "", certificate = "", tests = "", buildFile = "")

    @Test fun allOmittedVersionsCanBeInspectedAndSelectedInBothDirections() {
        val skipped = version("skipped", omitted = "large.txt")
        val complete = version("complete", mapOf("note.txt" to "digest"))
        val empty = version("no-data")
        val versions = listOf(skipped, empty, complete)
        assertTrue(skipped.hasSourceEvidence)
        assertFalse(skipped.restorable)
        assertFalse(empty.hasSourceEvidence)
        assertEquals(listOf(complete), skipped.sourceComparisonCandidates(versions))
        assertEquals(listOf(skipped), complete.sourceComparisonCandidates(versions))
        val forward = skipped.sourceListing(complete)
        val reverse = complete.sourceListing(skipped)
        assertEquals(mapOf("note.txt" to StudioSourceChange.CURRENT_UNAVAILABLE), forward.changes)
        assertEquals(mapOf("note.txt" to StudioSourceChange.OTHER_UNAVAILABLE), reverse.changes)
        assertEquals(listOf("note.txt"), forward.paths)
        assertEquals(StudioSourceNotice.PARTIAL, forward.notice)
        assertEquals(StudioSourceNotice.PARTIAL, reverse.notice)
        assertFalse(forward.changes.getValue("note.txt").showDiff)
        assertFalse(reverse.changes.getValue("note.txt").showDiff)
    }

    @Test fun browsingAndComparingZeroFilesIsNotAnEqualityClaim() {
        val omitted = version("first", omitted = "part-a.txt")
        val other = version("second", omitted = "part-b.txt")
        assertEquals(emptyList<String>(), omitted.sourceListing().paths)
        assertEquals(StudioSourceNotice.NO_CONTENT, omitted.sourceListing().notice)
        for ((current, comparison) in listOf(omitted to other, other to omitted)) {
            assertEquals(listOf(comparison), current.sourceComparisonCandidates(listOf(current, comparison)))
            val listing = current.sourceListing(comparison)
            assertTrue(listing.paths.isEmpty())
            assertTrue(listing.changes.isEmpty())
            assertEquals(StudioSourceNotice.NO_CONTENT_EITHER, listing.notice)
        }
    }

    @Test fun matchingPartialAndCompleteSnapshotsKeepSeparateNotices() {
        val full = version("full", mapOf("readme.md" to "d1", "a.txt" to "d2"))
        val partial = full.copy(id = "partial", omitted = "skipped.txt")
        assertEquals(listOf("a.txt", "readme.md"), partial.sourceListing().paths)
        assertEquals(StudioSourceNotice.BROWSE_PARTIAL, partial.sourceListing().notice)
        assertEquals(StudioSourceNotice.PARTIAL_MATCH, partial.sourceListing(full).notice)
        assertEquals(StudioSourceNotice.PARTIAL_MATCH, full.sourceListing(partial).notice)
        assertEquals(StudioSourceNotice.MATCH, full.sourceListing(full.copy(id = "same")).notice)
        assertNull(full.sourceListing().notice)
        assertNull(full.sourceListing(full.copy(source = mapOf("a.txt" to "changed"))).notice)
        assertTrue(full.restorable)
        assertFalse(partial.restorable)
    }
}
