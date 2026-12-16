package dev.aah.lab

import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioWebAssetLoadTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun requestsOnlyDeclaredAssetsAndUniqueNestedCssInTheOpenedFolder() {
        val read = mutableListOf<String>()
        val svg = """<svg xmlns="http://www.w3.org/2000/svg"><rect width="4" height="4"/></svg>"""
        val html = """
            <!doctype html>
            <link rel=stylesheet href="./theme/base.css?v=2">
            <link rel="alternate stylesheet" href="alternate.css">
            <link rel="stylesheet" disabled href="disabled.css">
            <style>p { background-image: url('./inline.svg') }</style>
            <img src='inline.svg' src='duplicate.svg' alt='a > b'>
            <!-- <img src="comment.svg"> -->
            <script>const demonstration = '<img src="template.svg">'</script>
            <img src="../other.svg"><img src="https://example.invalid/demo.svg">
            <img src="./labels/local.svg">
        """.trimIndent()
        val result = loadStudioWebAssets("demo/page.html", html) { path, limit ->
            read += path
            when (path) {
                "demo/theme/base.css" -> "@import './second.css'; p{background:url('art/icon.svg'),url('../inline.svg')}"
                "demo/theme/second.css" -> "/* url(ignored.svg) */ @import './base.css'; p{color:#fff}"
                "demo/inline.svg", "demo/labels/local.svg", "demo/theme/art/icon.svg" -> svg
                else -> error("Unrequested asset: $path")
            }.toByteArray().also { assertTrue(it.size <= limit) }
        }
        assertFalse(result.incomplete)
        assertEquals(listOf("demo/theme/base.css", "demo/inline.svg", "demo/labels/local.svg",
            "demo/theme/second.css", "demo/theme/art/icon.svg"), read)
    }

    @Test fun boundsReadsAndDoesNotPretendThatAMissingAssetWasLoaded() {
        val refs = (1..40).joinToString("") { "<link rel=stylesheet href='style$it.css'>" }
        var reads = 0
        val result = loadStudioWebAssets("index.html", refs) { _, limit ->
            reads++
            assertTrue(limit <= 256 * 1024)
            "p{color:red}".toByteArray()
        }
        assertEquals(MAX_OFFLINE_PREVIEW_ASSET_ENTRIES, reads)
        assertTrue(result.incomplete)
        assertTrue(loadStudioWebAssets("site/index.html", "<img src='missing.svg'>") { _, _ -> null }.incomplete)
        val bytes = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(bytes, ByteArrayInputStream(bytes).readStudioWebAsset(4))
        assertNull(ByteArrayInputStream(bytes).readStudioWebAsset(3))
    }

    @Test fun archiveKeepsAssetVersionsSeparateAndNeverFillsMissingHistory() {
        val library = StudioLibrary(tmp.newFolder())
        val page = "<!doctype html><link rel=stylesheet href='styles.css'><p>同名文件</p>"
        val oldSourceCss = "body{background:url('only-old.svg')}"
        val newCss = "body{background:url('only-new.svg')}"
        val svg = """<svg xmlns="http://www.w3.org/2000/svg"><rect width="4" height="4"/></svg>"""
        val old = library.save("p", "old", null,
            SourceInput(mapOf("site/styles.css" to oldSourceCss, "site/only-old.svg" to svg)),
            texts = mapOf("site/index.html" to page))
        val missing = library.save("p", "middle", null, null, texts = mapOf("site/index.html" to page))
        val new = library.save("p", "new", null, null, texts = mapOf(
            "site/index.html" to page, "site/styles.css" to newCss, "site/only-new.svg" to svg,
        ))
        assertFalse(library.openOfflinePreviewAssets(old, "site/index.html", page).incomplete)
        assertFalse(library.openOfflinePreviewAssets(new, "site/index.html", page).incomplete)
        assertTrue(library.openOfflinePreviewAssets(missing, "site/index.html", page).incomplete)
        library.file(old, "site/styles.css", source = true).writeText(newCss)
        assertTrue(library.openOfflinePreviewAssets(old, "site/index.html", page).incomplete)
        assertFalse(library.openOfflinePreviewAssets(new, "site/index.html", page).incomplete)
    }
}
