package dev.aah.gradleworker

import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkerReadinessTest {
    @get:Rule val folder = TemporaryFolder()
    private val metadata = "modules-2/metadata-2.107/module-metadata.bin"
    private fun hash(text: String, algorithm: String = "SHA-256") =
        MessageDigest.getInstance(algorithm).digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    private val key = hash("library", "SHA-1")
    private val artifact = "modules-2/files-2.1/example/test/1/$key/test-1.jar"

    private fun archive(vararg entries: Pair<String, String>): File = folder.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { out ->
            for ((name, content) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(content.toByteArray())
                out.closeEntry()
            }
        }
    }

    @Test fun validPackageIsReadOnlyStructuralEvidence() {
        val file = archive(artifact to "library", metadata to "index")
        val original = file.readBytes()
        OfflineCache.validate(file, verifyContents = true)
        assertEquals(WorkerInput.PRESENT, WorkerReadiness.dependencies(file).state)
        assertNull(WorkerReadiness.dependencies(file).missingHashes)
        assertEquals(true, original.contentEquals(file.readBytes()))
        assertEquals(listOf(file), folder.root.listFiles()!!.toList())
    }

    @Test fun absentCoordinatesAreReportedByHashOnlyInInputOrder() {
        val file = archive(artifact to "library", metadata to "index", artifact.replace("/1/", "/3/")
            .replace("test-1.jar", "test-3.pom") to "library")
        val keys = listOf(2, 3, 1, 4).map { hash("example:test:$it") }
        val evidence = WorkerReadiness.dependencies(file, keys)
        assertEquals(WorkerInput.PRESENT, evidence.state)
        assertEquals(listOf(keys[0], keys[3]), evidence.missingHashes)
        assertEquals(emptyList<String>(), WorkerReadiness.dependencies(file, listOf(keys[2])).missingHashes)
        assertNull(WorkerReadiness.dependencies(archive(artifact to "library"), keys).missingHashes)
        assertNull(WorkerReadiness.dependencies(File(folder.root, "missing"), keys).missingHashes)
    }

    @Test fun rejectMalformedOrUnboundedProbes() {
        val file = archive(artifact to "library", metadata to "index")
        val keys = (1..65).map { hash("example:test:$it") }
        assertEquals(63, WorkerReadiness.dependencies(file, keys.take(64)).missingHashes?.size)
        for (items in listOf(keys, listOf("example:test:1"), listOf(keys[0].uppercase()), emptyList(),
                listOf(keys[0], keys[0]))) {
            assertThrows(IllegalArgumentException::class.java) { WorkerReadiness.dependencies(file, items) }
        }
    }

    @Test fun missingAndUnreadableAreDifferentFromCorruptArchives() {
        assertEquals(WorkerInput.MISSING, WorkerReadiness.dependencies(File(folder.root, "not-imported")).state)
        assertEquals(WorkerInput.UNKNOWN, WorkerReadiness.inspect { throw AccessDeniedException("private") })
        assertEquals(WorkerInput.UNKNOWN, WorkerReadiness.inspect { throw IOException("unavailable") })
        assertEquals(WorkerInput.UNKNOWN, WorkerReadiness.inspect { throw SecurityException() })
        assertEquals(WorkerInput.INVALID, WorkerReadiness.dependencies(folder.newFile().apply { writeText("corrupt") }).state)
        assertEquals(WorkerInput.INVALID, WorkerReadiness.dependencies(folder.newFolder()).state)
        if (File.separatorChar == '/') {
            val file = archive(artifact to "library", metadata to "index")
            val link = Files.createSymbolicLink(folder.root.resolve("not-a-file").toPath(), file.toPath())
            assertEquals(WorkerInput.INVALID, WorkerReadiness.dependencies(link.toFile()).state)
        }
    }

    @Test fun incompleteOrIncompatibleArchivesAreInvalid() {
        for (file in listOf(
            archive(), archive(artifact to "library"), archive(metadata to "index"),
            archive(artifact to "library", metadata to ""),
            archive(artifact to "library", metadata.replace("107", "106") to "index"),
            archive(artifact to "library", metadata to "index", "other/file" to "foreign"),
            archive(artifact to "library", metadata to "index", "modules-2/metadata-2.107/../bad" to "bad"),
            archive(artifact.replace(key, "not-a-cache-key") to "library", metadata to "index"),
        )) {
            assertEquals(WorkerInput.INVALID, WorkerReadiness.dependencies(file).state)
            assertThrows(IllegalArgumentException::class.java) { OfflineCache.validate(file, verifyContents = true) }
        }
    }

    @Test fun importChecksTheActualCacheKey() {
        val file = archive(artifact to "different", metadata to "index")
        assertThrows(IllegalArgumentException::class.java) { OfflineCache.validate(file, verifyContents = true) }
    }

    @Test fun importRejectsTruncatedContent() {
        val file = archive(artifact to "library", metadata to "index")
        file.writeBytes(file.readBytes().dropLast(8).toByteArray())
        assertEquals(WorkerInput.INVALID, WorkerReadiness.dependencies(file).state)
        assertThrows(IOException::class.java) { OfflineCache.validate(file, verifyContents = true) }
    }
}
