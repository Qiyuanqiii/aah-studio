package dev.aah.lab

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioVersionLineageTest {
    @get:Rule val files = TemporaryFolder()
    private val root: File get() = File(files.root, "library")
    private val library get() = StudioLibrary(root) // Reopen between each operation.

    private fun save(project: String, n: String, guide: Boolean = true) = library.save(project, "Demo", null,
        SourceInput(mapOf("Main.kt" to n) + if (guide) mapOf("Guide.md" to "unchanged") else emptyMap()))

    // Set the displayed date independently of the filesystem's creation order, without relying on sleeps.
    private fun manifest(v: StudioVersion, date: Long, legacy: Boolean = false) {
        val file = File(File(root, v.id), "version.json")
        val json = Json.parseToJsonElement(file.readText()).jsonObject.toMutableMap()
        json["date"] = JsonPrimitive(date)
        if (legacy) json.remove("archiveOrder")
        file.writeText(JsonObject(json).toString())
    }

    @Test fun aClockCorrectionDoesNotForkTheChainOrChangeTheDefaultDiff() {
        val one = save("p", "v1", guide = false)
        manifest(one, Long.MAX_VALUE)
        val two = save("p", "v2")
        assertEquals(one.id, two.previous)
        val other = save("q", "different")
        assertEquals("", other.previous)
        val three = save("p", "v3")
        val all = library.list()
        assertEquals(listOf(three.id, other.id, two.id, one.id), all.map { it.id })
        val parent = all.single { it.id == three.previous }
        assertEquals(two.id, parent.id)
        assertEquals(listOf("Main.kt" to StudioSourceChange.MODIFIED), compareVersionSources(three, parent).changes.toList())
        assertEquals(listOf("Guide.md" to StudioSourceChange.ADDED, "Main.kt" to StudioSourceChange.MODIFIED),
            compareVersionSources(three, one).changes.toList())
        library.remove(two) // Interior deletion does not turn an older survivor into the head.
        assertEquals(three.id, save("p", "v4").previous)
        assertEquals(other.id, save("q", "next").previous)
    }

    @Test fun anUnpublishedVersionNeverBecomesTheNextParent() {
        val first = save("p", "original")
        assertThrows(IllegalStateException::class.java) {
            library.save("p", "Demo", null, null, publishArchive = { _, _ -> error("cancelled before publication") })
        }
        assertEquals(listOf(first.id), library.list().map { it.id })
        val second = save("p", "replacement")
        assertEquals(first.id, second.previous)
        library.remove(second)
        assertEquals(first.id, save("p", "after removal").previous)
    }

    @Test fun legacyLinksOutrankWallTimeAndAmbiguousOldForksAreNotInvented() {
        val one = save("p", "legacy 1")
        val two = save("p", "legacy 2")
        manifest(one, 2000, legacy = true)
        manifest(two, 1000, legacy = true)
        assertEquals(two.id, save("p", "first new").previous)

        val a = save("q", "one")
        val b = save("q", "two")
        val c = save("q", "three")
        for (v in listOf(a, b, c)) manifest(v, 123, legacy = true)
        library.remove(b)
        assertEquals("", save("q", "ambiguous legacy tips").previous)
    }
}
