package dev.aah.lab

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioArchiveTest {
    @get:Rule val temp = TemporaryFolder()

    // Match the digest spelling used in existing version directories and edit journals.
    private fun original(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun hashesPreserveLeadingZerosAndCloseShortAndFailedReads() {
        for (size in listOf(0, 1, 255, 65535, 65536, 65537)) {
            val bytes = ByteArray(size) { it.toByte() }
            val source = object : ByteArrayInputStream(bytes) {
                var closed = false
                override fun read(target: ByteArray, offset: Int, length: Int) =
                    super.read(target, offset, minOf(17, length))
                override fun close() { closed = true }
            }
            assertEquals(original(bytes), source.studioHash())
            assertTrue(source.closed)
        }
        val failed = object : ByteArrayInputStream(byteArrayOf(1)) {
            var closed = false
            override fun read(target: ByteArray, offset: Int, length: Int): Int = throw IOException("read")
            override fun close() { closed = true }
        }
        assertThrows(IOException::class.java) { failed.studioHash() }
        assertTrue(failed.closed)
    }

    @Test fun zipAndDirectoryApplyTheSameSizeEncodingAndOmissionRules() {
        val accepted = mapOf("empty.kt" to "", "代码.kt" to "\uFEFF// 例🙂\r\n", "page.txt" to "x".repeat(1024 * 1024))
        val excluded = mapOf("large.kt" to ByteArray(1024 * 1024 + 1) { 65 },
            "broken.kt" to byteArrayOf(0xC3.toByte()), "nul.txt" to byteArrayOf(0),
            "omit.txt" to "fixture-only".toByteArray(), "local.properties" to "ignored".toByteArray())
        val directory = temp.newFolder()
        val archive = temp.newFile("sources.zip")
        ZipOutputStream(archive.outputStream()).use { output ->
            for ((path, bytes) in accepted.mapValues { it.value.toByteArray() } + excluded) {
                directory.resolve(path).writeBytes(bytes)
                output.putNextEntry(ZipEntry(path))
                output.write(bytes)
                output.closeEntry()
            }
        }
        for (input in listOf(directory, archive)) {
            val files = SourceInput.read(input, listOf("fixture-only"))
            assertEquals(accepted, files.text)
            assertEquals(excluded.keys, files.omitted.toSet())
        }
    }

    @Test fun directoryFilesThatGrowOrShrinkWhileOpeningAreOmitted() {
        val root = temp.newFolder()
        root.resolve("App.kt").writeText("xyz")
        for (hint in listOf(0L, 2L, 4L)) {
            val changing = object : File(root.path) {
                override fun listFiles(): Array<File> = arrayOf(object : File(root, "App.kt") {
                    override fun length() = hint
                })
            }
            val read = SourceInput.read(changing, emptyList())
            assertTrue(read.text.isEmpty())
            assertEquals(listOf("App.kt"), read.omitted)
        }
    }

    @Test fun sourceRestorationUsesVerifiedBytesForSmallAndLegacyLargeEntries() {
        val root = temp.newFolder()
        val library = StudioLibrary(root)
        val path = "app/中文.kt"
        val text = linkedMapOf(path to "甲\r\n🍰", "empty.kt" to "", "legacy.txt" to "z".repeat(1024 * 1024 + 1))
        val saved = library.save("p", "name", null, SourceInput(text), texts = mapOf(path to "other"))
        val reopened = StudioLibrary(root)
        assertEquals(saved, reopened.list().single())
        assertEquals(text, reopened.sources(saved))
        assertEquals(text.mapValues { original(it.value.toByteArray()) }, saved.source)
        assertEquals("other", reopened.file(saved, path).readText())
        val file = root.resolve(saved.id).resolve("source").resolve(original(path.toByteArray()))
        assertEquals(text.getValue(path), file.readText())
        file.writeText("乙\r\n🍰")
        assertThrows(IllegalStateException::class.java) { reopened.sources(saved) }
        assertTrue(file.delete())
        assertThrows(IllegalStateException::class.java) { reopened.sources(saved) }
    }
}
