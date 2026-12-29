package dev.aah.lab

import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioArchiveRecoveryTest {
    @get:Rule val disk = TemporaryFolder()

    @Test fun nextWriteReclaimsInterruptedPrivateDirectoriesButNeverOtherFiles() {
        val root = disk.newFolder("archive")
        val live = StudioLibrary(root).save("p", "published", null, null, texts = mapOf("result.md" to "kept"))
        fun stranded(name: String) = File(root, name).apply {
            resolve("files").mkdirs()
            resolve("files/partial.bin").writeBytes(ByteArray(4096))
        }
        val stage = stranded(".${UUID.randomUUID()}")
        val trash = stranded(".deleted-${UUID.randomUUID()}")
        val unrelated = stranded(".unrelated")
        val similar = stranded(".deleted-not-a-uuid")
        val library = StudioLibrary(root)
        assertEquals(listOf(live), library.list())
        assertTrue(stage.exists() && trash.exists()) // Merely browsing is read-only.
        val next = library.save("p", "later", null, null, texts = mapOf("result.md" to "new"))
        assertFalse("abandoned staging data still occupies space", stage.exists())
        assertFalse("committed deletion still occupies space", trash.exists())
        assertTrue(unrelated.resolve("files/partial.bin").isFile && similar.isDirectory)
        assertEquals("kept", library.file(live, "result.md").readText())
        assertEquals(live.id, next.previous)
    }

    @Test fun restorePublicationCallbackCanReenterWithoutDeletingItsLiveStage() {
        val root = disk.newFolder("nested")
        val outerLibrary = StudioLibrary(root)
        val outer = outerLibrary.save("outer", "outer", null, null, texts = mapOf("result.txt" to "outer"),
            publishArchive = { _, publish ->
                StudioLibrary(root).save("inner", "inner", null, null, texts = mapOf("result.txt" to "inner"))
                publish()
            })
        assertEquals(2, outerLibrary.list().size)
        assertEquals("outer", outerLibrary.file(outer, "result.txt").readText())
    }
}
