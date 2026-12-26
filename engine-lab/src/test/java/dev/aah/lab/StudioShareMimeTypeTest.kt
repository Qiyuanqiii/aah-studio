package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioShareMimeTypeTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun usesTheOriginalDeliverableNameRatherThanTheHashNamedFile() {
        val root = tmp.newFolder()
        val library = StudioLibrary(root)
        val paths = mapOf("slides/index.html" to "text/html", "点子.HTM" to "text/html", "图.SVG" to "image/svg+xml",
            "notes.html.txt" to "text/plain", "doc.html/notes" to "text/plain")
        val version = library.save("project", "archive", null, null, texts = paths.mapValues { "sample" })
        for ((path, expected) in paths) {
            assertEquals("sample", library.file(version, path).readText())
            assertEquals(expected, version.shareMimeType(path))
            val segments = listOf("versions", version.id, "files", library.file(version, path).name)
            assertEquals(expected, archivedFileMimeType(root, segments))
            assertNull(archivedFileMimeType(root, listOf("versions", version.id, "source", segments.last())))
        }
        // A valid filename under another FileProvider root is still handled by FileProvider itself.
        assertNull(archivedFileMimeType(root, listOf("builds", "demo.apk")))
    }

    @Test fun retainsThePackageTypeForTheActualArchivedApk() {
        val library = StudioLibrary(tmp.newFolder())
        val apk = tmp.newFile("output.apk").apply { writeText("fixture package bytes") }
        val version = library.save("project", "archive", null, null, outputs = mapOf(apk.name to apk),
            packageName = "dev.example.sample", expectedApk = apk.inputStream().studioHash())
        assertEquals("application/vnd.android.package-archive", version.shareMimeType(apk.name))
    }
}
