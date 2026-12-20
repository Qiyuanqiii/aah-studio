package dev.aah.lab

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioArchiveDirectoryWindowTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun parentRetainsItsLoadedPageThroughMemberAndNestedNavigation() {
        val paths = (0..55).map { "d%02d/nested/member.txt".format(it) } + "root.txt"
        archive(paths).use { zip ->
            val root = ArchiveDirectoryWindow("")
            root.receive(0, zip.list())
            val next = checkNotNull(root.page.nextOffset)
            root.requestNext(next)
            root.receive(next, zip.list(offset = next))
            val expected = root.page.entries.toList()
            assertEquals(57, expected.size)
            val directory = ArchiveDirectoryWindow(expected.first { it.name == "d55" }.path, root)
            directory.receive(0, zip.list(directory.path))
            val nested = ArchiveDirectoryWindow(directory.page.entries.single().path, directory)
            nested.receive(0, zip.list(nested.path))
            assertEquals("body", zip.readText(nested.page.entries.single().path).page(1))
            assertSame(directory, nested.parent)
            assertSame(root, directory.parent)
            assertEquals(expected, directory.parent!!.page.entries)
            assertNull(root.page.nextOffset)
        }
    }

    @Test fun pendingPageCanResumeButStaleCallbacksCannotAppendTwice() {
        archive((0..99).map { "f%02d.txt".format(it) }).use { zip ->
            val folder = ArchiveDirectoryWindow("")
            val first = zip.list()
            folder.receive(0, first)
            val offset = checkNotNull(first.nextOffset)
            folder.requestNext(offset)
            // A cancelled read did not deliver its page: the same offset is still pending.
            assertEquals(offset, folder.requestedOffset)
            assertEquals(0, folder.loadedOffset)
            val more = zip.list(offset = offset)
            folder.receive(offset, more)
            folder.receive(0, first)
            folder.receive(offset, more)
            assertEquals(first.entries + more.entries, folder.page.entries)
            assertEquals(96, folder.page.nextOffset)
            // A fresh dialog has no cached page or parent from this archive.
            val fresh = ArchiveDirectoryWindow("")
            assertEquals(emptyList<StudioArchiveEntry>(), fresh.page.entries)
            assertEquals(-1, fresh.loadedOffset)
            assertNull(fresh.parent)
        }
    }

    private fun archive(paths: List<String>): StudioArchivePreview {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for (path in paths) {
                out.putNextEntry(ZipEntry(path))
                out.write("body".toByteArray())
                out.closeEntry()
            }
        }
        return StudioArchivePreview.openSnapshot("sample.zip", bytes.toByteArray().inputStream(), temp.root)
    }
}
