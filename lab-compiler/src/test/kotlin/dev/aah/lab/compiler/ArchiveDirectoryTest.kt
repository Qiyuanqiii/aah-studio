package dev.aah.lab.compiler

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveDirectoryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun nestedResourcesAndLibrariesAreCreatedOnlyOnce() {
        val files = ArchiveDirectory(temp.newFolder())
        for (name in listOf("libc++_shared.so", "assets/图片..png", "jre/lib/server/libjvm.so", "classpath/001/classes.jar")) {
            val file = files.copy(name, "first".byteInputStream()) { "duplicate" }
            val failure = assertThrows(IllegalStateException::class.java) {
                files.copy(name, "second".byteInputStream()) { "duplicate" }
            }
            assertEquals("duplicate", failure.message)
            assertEquals("first", file.readText())
        }
    }

    @Test fun invalidNamesCannotCreateFilesOrDirectories() {
        val root = temp.newFolder()
        val files = ArchiveDirectory(root)
        for (name in listOf("", ".", "..", "../other/note", "/absolute", "x/../note", "x/./note",
            "x\\note", "x//note", "C:/note", "x/\u0000note", "x/")) {
            assertThrows(name, IllegalStateException::class.java) { files.target(name) }
        }
        assertEquals(emptyList<File>(), root.listFiles()!!.toList())
        assertFalse(temp.root.resolve("other").exists())
    }

    @Test fun preexistingEntriesCannotRedirectExtraction() {
        val root = temp.newFolder()
        val child = root.resolve("assets")
        if (File.separatorChar == '/') Files.createSymbolicLink(child.toPath(), temp.newFolder().toPath()) else check(child.mkdir())
        assertThrows(IllegalStateException::class.java) { ArchiveDirectory(root) }
    }

    @Test fun aarLibraryPathsAreValidatedBeforeTakingTheFileName() {
        assertEquals("classes.jar", aarClasspathJar("classes.jar"))
        assertEquals("service.jar", aarClasspathJar("libs/nested/service.jar"))
        assertNull(aarClasspathJar("assets/data.jar"))
        for (name in listOf("libs/../service.jar", "libs//service.jar", "libs/..\\service.jar")) {
            assertThrows(name, IllegalStateException::class.java) { aarClasspathJar(name) }
        }
    }
}
