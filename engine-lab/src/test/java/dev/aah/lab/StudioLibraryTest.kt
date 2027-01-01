package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class StudioLibraryTest {
    private val root = Files.createTempDirectory("studio-library").toFile()
    private val library = StudioLibrary(root.resolve("library"))
    private val path = "app/src/main/assets/picture.svg"

    @Test fun olderVersionsRequiringDeletionMustOpenAsCopies() {
        val first = mapOf("Counter.kt" to "a")
        val extra = "CounterSnapshot.kt"
        val second = first + (extra to "b")
        assertEquals(setOf(extra), restoreRemovals(second, first))
        assertEquals(setOf(extra), restoreRemovals(second, first + ("Other.kt" to "b")))
        assertTrue(restoreRemovals(first, second).isEmpty())
        assertTrue(restoreRemovals(first, first).isEmpty())
        assertTrue(restoreRemovals(first, mapOf("Counter.kt" to "edit")).isEmpty())
        assertEquals(listOf(extra), versionConflicts(second, second + (extra to "external edit")))
    }

    @Test fun selectedContentSurvivesReplacementAndFailedCopy() {
        fun save(value: String) = library.save("uri-a", "same", null, SourceInput(mapOf(path to value)),
            texts = mapOf(path to value))
        val first = save("<svg/>")
        val next = save("<svg><circle/></svg>")
        assertEquals(first.id, next.previous)
        assertEquals(mapOf(path to StudioSourceChange.MODIFIED), compareVersionSources(next, first).changes)
        assertThrows(IllegalStateException::class.java) {
            library.save("uri-a", "same", null, null, mapOf("new.apk" to root.resolve("bad").apply { writeText("broken") }),
                packageName = "test.app", expectedApk = "wrong")
        }
        assertEquals(2, library.list().size)
        assertEquals("<svg/>", library.file(first, path).readText())
        assertEquals(listOf(path), versionConflicts(first.source, next.source))
        assertEquals(first.source[path], studioDigest(library.sources(first).getValue(path)))
        library.remove(next)
        assertEquals(first, library.list().single())
        val other = library.save("uri-b", "same", null, null, texts = mapOf(path to "<svg/>"))
        assertEquals("", other.previous)
        assertFalse(other.restorable)
    }

    @Test fun excludesSecretsAndRejectsTampering() {
        val inputs = root.resolve("input").apply { mkdirs() }
        inputs.resolve("local.properties").writeText("private")
        inputs.resolve("auth.kt").writeText("private-credential")
        inputs.resolve("App.kt").writeText("fun main() = Unit")
        val source = SourceInput.read(inputs, listOf("private-credential"))
        assertEquals(setOf("App.kt"), source.stamps.keys)
        assertEquals(2, source.omitted.size)
        val saved = library.save("uri", "test", null, source, texts = mapOf(path to "<svg/>"))
        assertFalse(saved.restorable)
        library.file(saved, path).writeText("changed")
        assertThrows(IllegalStateException::class.java) { library.file(saved, path) }
        assertThrows(IllegalStateException::class.java) {
            library.save("uri", "test", null, null, texts = mapOf("../key" to "abc"))
        }
    }
}
