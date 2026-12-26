package dev.aah.lab

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class StudioLibraryRevisionTest {
    @Test fun revisionsFollowTheVisibleArchiveEvenWithoutATask() {
        val root = Files.createTempDirectory("live-library").toFile()
        try {
            val library = StudioLibrary(root)
            val revision = library.revision
            val initial = revision.value
            // A restored worker result can finish after the Library is opened, with no waiting task.
            val v = library.save("p", "Counter", null, null, texts = mapOf("index.html" to "result"),
                publishArchive = { version, publish ->
                    assertTrue(library.list().isEmpty())
                    assertEquals(initial, revision.value)
                    publish()
                    assertTrue(revision.value > initial)
                    assertEquals(version.id, library.list().single().id)
                })
            val saved = revision.value
            library.evidence("missing", "", "test", "no such work")
            assertEquals(saved, revision.value)
            library.evidence(v.change, v.buildFile, "test", "passed")
            assertTrue(revision.value > saved)
            assertEquals("passed", library.list().single().evidence["test"])
            val evidence = revision.value
            library.screenshot(v.change, v.buildFile, byteArrayOf(1, 2, 3))
            assertTrue(revision.value > evidence)
            assertArrayEquals(byteArrayOf(1, 2, 3), library.screenshotFile(library.list().single()).readBytes())
            val updated = revision.value
            assertThrows(IllegalStateException::class.java) {
                library.save("p", "cancelled", null, null, publishArchive = { _, _ -> error("not published") })
            }
            assertEquals(updated, revision.value)
            assertEquals(listOf(v.id), library.list().map { it.id })
            library.remove(v)
            assertTrue(revision.value > updated)
            assertTrue(library.list().isEmpty())
        } finally { root.deleteRecursively() }
    }
}
