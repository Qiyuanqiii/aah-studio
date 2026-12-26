package dev.aah.lab

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioArchivePreviewTest {
    @Test fun browsesActualAndImplicitFoldersAndOnlyOpensSupportedText() = inCache { cache ->
        val contents = archive("readme.txt" to "工程说明".toByteArray(),
            "examples/demo.HTML" to "<p>示例菜单</p>".toByteArray(),
            "examples/banner.svg" to """<svg xmlns="http://www.w3.org/2000/svg"/>""".toByteArray(),
            "assets/" to byteArrayOf(), "empty.txt" to byteArrayOf(),
            "examples/backup.zip" to archive("copy.txt" to "副本".toByteArray()))
        StudioArchivePreview.openSnapshot("demo.zip", contents.inputStream(), cache).use { preview ->
            assertEquals("demo.zip", preview.displayName)
            assertEquals(contents.size.toLong(), preview.byteCount)
            val root = preview.list()
            assertEquals(listOf("assets", "examples", "empty.txt", "readme.txt"), root.entries.map { it.name })
            assertTrue(root.entries[0].isDirectory)
            assertTrue(root.entries[1].isDirectory)
            assertTrue(preview.list("assets").entries.isEmpty())
            assertNull(root.nextOffset)
            val rows = preview.list("examples").entries
            assertEquals(listOf("backup.zip", "banner.svg", "demo.HTML"), rows.map { it.name })
            assertFalse(rows.first().canReadText)
            assertThrows(StudioArchivePreviewException::class.java) { preview.readText(rows.first().path) }
            assertEquals("<p>示例菜单</p>", preview.readText(rows.last().path).page(1))
            assertEquals("""<svg xmlns="http://www.w3.org/2000/svg"/>""", preview.readText(rows[1].path).page(1))
            assertEquals("", preview.readText("empty.txt").page(1))
        }
    }

    @Test fun textPagesPreserveUtf8CharactersCrLfAndExactSourceBytes() = inCache { cache ->
        val text = "x".repeat(2047) + "\r\n🐾" + ("日本語、汉字、🐾\r\n" + "x".repeat(521)).repeat(40)
        val bytes = text.toByteArray(Charsets.UTF_8)
        StudioArchivePreview.openSnapshot("multilingual.zip", archive("wide.txt" to bytes).inputStream(), cache).use {
            val source = it.readText("wide.txt")
            assertTrue(source.pageCount > 5)
            val pages = (1..source.pageCount).map(source::page)
            assertTrue(pages.all { page -> page.toByteArray(Charsets.UTF_8).size <= 2048 })
            assertFalse(pages.any { page -> page.endsWith('\r') || '\ufffd' in page })
            assertArrayEquals(bytes, pages.joinToString("").toByteArray(Charsets.UTF_8))
            assertThrows(IllegalArgumentException::class.java) { source.page(0) }
        }
    }

    @Test fun sourcePageNumbersAreAbsoluteWithoutChangingEntryBytes() = inCache { cache ->
        val files = mapOf(
            "empty.txt" to "",
            "fixed.txt" to "1234567\n".repeat(520),
            "mixed.txt" to ("中\r文\n🌊\r\n").repeat(750),
            "wrapped.txt" to ("a".repeat(2047) + "\r\n" + "🌊".repeat(1600) + "\rfinal\n"),
        )
        val data = archive(*files.map { it.key to it.value.encodeToByteArray() }.toTypedArray())
        StudioArchivePreview.openSnapshot("source.zip", data.inputStream(), cache).use { zip ->
            for ((name, original) in files) {
                val source = zip.readText(name)
                val restored = StringBuilder()
                for (page in 1..source.pageCount) {
                    val expected = 1 + Regex("\r\n|[\r\n]").findAll(restored).count()
                    assertEquals("$name page $page", expected, source.firstLine(page))
                    restored.append(source.page(page))
                }
                assertEquals(original, restored.toString())
                if (name == "fixed.txt") assertEquals(listOf(1, 257, 513), (1..source.pageCount).map(source::firstLine))
            }
        }
    }

    @Test fun aBlankLineAtThePageBoundaryKeepsTheEditorAndArchiveInSync() = inCache { cache ->
        val first = "a".repeat(2046) + "\r"
        val text = first + "\r\nb"
        val data = archive("blank.txt" to text.toByteArray())
        StudioArchivePreview.openSnapshot("lines.zip", data.inputStream(), cache).use { zip ->
            val source = zip.readText("blank.txt")
            assertEquals(first, source.page(1))
            assertEquals("\r\nb", source.page(2))
            assertEquals(2, source.firstLine(2))
            val cursor = StudioCodeLines(source.page(2)).cursorAt(2)
            assertEquals(3, source.firstLine(2) + cursor.lineBreaks)
        }
    }

    @Test fun stablePageOffsetsListAllEntriesAndEmptyZipIsBrowsable() = inCache { cache ->
        val names = (0 until 99).map { "notes/note-%03d.txt".format(it) }
        val zip = archive(*names.asReversed().map { it to "测试".toByteArray() }.toTypedArray())
        StudioArchivePreview.openSnapshot("99 notes.zip", zip.inputStream(), cache).use {
            val paths = mutableListOf<String>()
            var offset: Int? = 0
            while (offset != null) {
                val page = it.list("notes", offset)
                paths += page.entries.map(StudioArchiveEntry::path)
                offset = page.nextOffset
            }
            assertEquals(names, paths)
            assertThrows(StudioArchivePreviewException::class.java) { it.list("notes", 99) }
        }
        StudioArchivePreview.openSnapshot("empty.zip", archive().inputStream(), cache).use {
            assertEquals(StudioArchivePage(emptyList()), it.list())
        }
    }

    @Test fun limitsCompressedSourceEntryCountAndTextPageOpening() = inCache { cache ->
        val overSource = object : InputStream() {
            var remaining = STUDIO_ARCHIVE_SOURCE_BYTES + 1
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                val amount = minOf(remaining, length.toLong()).toInt()
                if (amount <= 0) return -1
                bytes.fill(0, offset, offset + amount)
                remaining -= amount
                return amount
            }
        }
        assertThrows(StudioArchivePreviewException::class.java) {
            StudioArchivePreview.openSnapshot("large.zip", overSource, cache)
        }
        val files = (0 until 129).map { "item-$it.txt" to "普通条目".toByteArray() }.toTypedArray()
        assertThrows(StudioArchivePreviewException::class.java) {
            StudioArchivePreview.openSnapshot("many.zip", archive(*files).inputStream(), cache)
        }
        val lengthy = archive("report.txt" to "detail\n".repeat(80000).toByteArray())
        StudioArchivePreview.openSnapshot("lengthy.zip", lengthy.inputStream(), cache).use {
            assertFalse(it.list().entries.single().canReadText)
            assertThrows(StudioArchivePreviewException::class.java) { it.readText("report.txt") }
        }
    }

    @Test fun droppingSnapshotClosesReadAccessAndRemovesCache() = inCache { cache ->
        val archive = archive("a.txt" to "original".toByteArray()).inputStream()
        val preview = StudioArchivePreview.openSnapshot("short.zip", archive, cache)
        archive.close()
        assertEquals("original", preview.readText("a.txt").page(1))
        preview.close()
        preview.close()
        assertThrows(StudioArchivePreviewException::class.java) { preview.list() }
        assertThrows(StudioArchivePreviewException::class.java) { preview.readText("a.txt") }
    }

    private fun inCache(block: (File) -> Unit) {
        val cache = Files.createTempDirectory("archive-preview-test-").toFile()
        try {
            block(cache)
            assertTrue(cache.list().orEmpty().isEmpty())
        } finally { cache.deleteRecursively() }
    }

    private fun archive(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { output ->
            entries.forEach { (name, content) ->
                output.putNextEntry(ZipEntry(name))
                output.write(content)
                output.closeEntry()
            }
        }
    }.toByteArray()
}
