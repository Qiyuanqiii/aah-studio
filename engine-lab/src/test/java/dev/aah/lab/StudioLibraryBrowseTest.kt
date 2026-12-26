package dev.aah.lab

import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class StudioLibraryBrowseTest {
    @Test fun unreadableManifestIsolatedOnlyForBrowsingAndRetryRecoversWithoutWrites() {
        val root = Files.createTempDirectory("archives").toFile()
        val library = StudioLibrary(root)
        val file = "README.md"
        val older = library.save("a", "first", null, SourceInput(mapOf(file to "source")), texts = mapOf(file to "one"))
        val newer = library.save("a", "second", null, null, texts = mapOf(file to "two"))
        val other = library.save("b", "another project", null, null, texts = mapOf(file to "three"))
        val index = File(root, "${newer.id}/version.json")
        val bytes = index.readBytes()
        val parked = File(index.parentFile, "version.paused")
        assertTrue(index.renameTo(parked))

        val fresh = StudioLibrary(root)
        val partial = fresh.browse()
        assertEquals(1, partial.unreadable)
        assertFalse(partial.complete)
        assertEquals(listOf(other, older), partial.versions)
        assertEquals("one", fresh.file(older, file).readText())
        assertEquals("three", fresh.file(other, file).readText())
        assertThrows(FileNotFoundException::class.java) { fresh.list() }
        assertThrows(FileNotFoundException::class.java) { fresh.save("c", "no write", null, null, texts = mapOf(file to "four")) }
        assertEquals(3, root.listFiles()!!.size)
        assertFalse(index.exists())
        assertArrayEquals(bytes, parked.readBytes())
        assertTrue(parked.renameTo(index))
        val after = fresh.browse()
        assertTrue(after.complete)
        assertEquals(listOf(other, newer, older), after.versions)
        assertEquals(after.versions, fresh.list())
        assertEquals(older.id, newer.previous)
    }

    @Test fun staleDeleteConfirmationCannotModifyAPartialLibrary() {
        val root = Files.createTempDirectory("stale-delete").toFile()
        try {
            val library = StudioLibrary(root)
            val file = "README.md"
            val selected = library.save("a", "selected", null, null, texts = mapOf(file to "keep"))
            val other = library.save("b", "other", null, null, texts = mapOf(file to "other"))
            assertTrue(library.browse().complete)

            val index = File(root, "${other.id}/version.json")
            val parked = File(index.parentFile, "version.paused")
            assertTrue(index.renameTo(parked))
            assertThrows(FileNotFoundException::class.java) { library.remove(selected) }
            assertEquals(listOf(selected), library.browse().versions)
            assertEquals("keep", library.file(selected, file).readText())
            assertFalse(File(root, ".deleted-${selected.id}").exists())

            assertTrue(parked.renameTo(index))
            library.remove(selected)
            assertEquals(listOf(other), library.list())
            assertThrows(IllegalStateException::class.java) { library.remove(selected) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun allUnreadableIsNotEmptyAndRootReadErrorsDoNotBecomePartialSuccess() {
        val parent = Files.createTempDirectory("browse-status").toFile()
        val root = File(parent, "library")
        val library = StudioLibrary(root)
        assertEquals(LibraryBrowseResult(emptyList(), 0), library.browse())
        assertTrue(root.mkdir())
        assertTrue(File(root, ".publishing").mkdir())
        assertEquals(LibraryBrowseResult(emptyList(), 0), library.browse())
        val v = library.save("p", "sample", null, null, texts = mapOf("index.html" to "ok"))
        val path = File(root, "${v.id}/version.json")
        path.writeText("{")
        val unreadable = library.browse()
        assertTrue(unreadable.versions.isEmpty())
        assertFalse(unreadable.complete)
        assertEquals(1, unreadable.unreadable)
        assertEquals("{", path.readText())
        val invalidRoot = File(parent, "not-a-directory").apply { writeText("not a library") }
        assertThrows(IllegalStateException::class.java) { StudioLibrary(invalidRoot).browse() }
    }
}
