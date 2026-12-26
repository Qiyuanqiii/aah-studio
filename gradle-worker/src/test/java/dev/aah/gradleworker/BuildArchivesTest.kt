package dev.aah.gradleworker

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BuildArchivesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun unpack(root: File, vararg paths: String) {
        val data = ByteArrayOutputStream()
        ZipOutputStream(data).use { zip ->
            for (name in paths) {
                zip.putNextEntry(ZipEntry(name))
                if (!name.endsWith('/')) zip.write("content".toByteArray())
                zip.closeEntry()
            }
        }
        BuildArchives.unpack(data.toByteArray().inputStream(), root, 1024, 10)
    }

    @Test fun projectDirectoriesAndFilesStayUnderTheNewRoot() {
        val root = temp.newFolder()
        unpack(root, "settings.gradle.kts", "app/", "app/src/main/示例.kt")
        assertEquals("content", root.resolve("settings.gradle.kts").readText())
        assertEquals("content", root.resolve("app/src/main/示例.kt").readText())
    }

    @Test fun ambiguousOrEscapingNamesAreRejectedBeforeCreatingParents() {
        for (name in listOf("../other/note", "x/../../other/", "/absolute", "x\\note", "C:/note", "x/./note", "x//note")) {
            val root = temp.newFolder()
            assertThrows(name, IllegalStateException::class.java) { unpack(root, name) }
            assertEquals(emptyList<File>(), root.listFiles()!!.toList())
        }
        assertFalse(temp.root.resolve("other").exists())
    }

    @Test fun populatedDirectoryCannotRedirectExtraction() {
        val root = temp.newFolder()
        val outside = temp.newFolder()
        val child = root.resolve("child")
        if (File.separatorChar == '/') Files.createSymbolicLink(child.toPath(), outside.toPath()) else check(child.mkdir())
        assertThrows(IllegalStateException::class.java) { unpack(root, "child/note") }
        assertFalse(outside.resolve("note").exists())
        assertFalse(child.resolve("note").exists())
    }
}
