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

    @Test fun htmlAmpersandFilenamesResolveOnceForProjectAndArchivePreviews() {
        val css = "body{background:url('sheet&amp;raw.svg')}"
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="3" height="2"/>"""
        val html = """
            <!doctype html><link rel="stylesheet" href="salt&amp;pepper.css">
            <img src="salt&#38;pepper.svg"><img src='salt&#x0026;pepper.svg'>
            <img src='twice&amp;amp;literal.svg'><img src='upper&AMP;case.svg'>
            <img src='plain&cheese.svg'><div style="background:url('attr&amp;decoded.svg')"></div>
            <style>i{background:url('tag&amp;raw.svg')}</style>
        """.trimIndent()
        val expected = mapOf("salt&pepper.css" to css, "salt&pepper.svg" to svg, "twice&amp;literal.svg" to svg,
            "upper&case.svg" to svg, "plain&cheese.svg" to svg, "attr&decoded.svg" to svg,
            "tag&amp;raw.svg" to svg, "sheet&amp;raw.svg" to svg)
        val files = expected.mapKeys { "site/${it.key}" }
        val project = tmp.newFolder()
        assertTrue(project.resolve("site").mkdir())
        files.forEach { (path, content) -> project.resolve(path).writeText(content) }
        val reads = mutableListOf<String>()
        val live = loadStudioWebAssets("site/index.html", html) { path, limit ->
            reads += path
            project.resolve(path).takeIf { it.isFile }?.inputStream()?.use { it.readStudioWebAsset(limit) }
        }
        assertEquals(files.keys, reads.toSet())
        assertEquals(files.size, reads.size)

        val library = StudioLibrary(tmp.newFolder())
        val version = library.save("demo", "assets", null, SourceInput(files), texts = mapOf("site/index.html" to html))
        val archived = library.openOfflinePreviewAssets(version, "site/index.html", html)
        for (loaded in listOf(live, archived)) {
            assertFalse(loaded.incomplete)
            assertEquals(files.size, loaded.assets.count)
            val origin = OfflinePreviewOrigin(loaded.assets)
            expected.forEach { (filename, content) ->
                val asset = origin.open(origin.documentUrl.substringBeforeLast('/') + "/" + filename, "GET", false)
                assertEquals(filename, content, asset?.open()?.bufferedReader()?.use { it.readText() })
            }
            val prepared = prepareOfflinePreview("site/index.html", html, origin) as OfflinePreviewDocument.Ready
            // Escaped once for the rewritten href and once for the outer srcdoc attribute.
            assertTrue(prepared.markup.contains("salt&amp;amp;pepper.css"))
        }
    }

    @Test fun omittedSemicolonUsesHtmlAttributeBoundaries() {
        assertEquals("menu&.css", decodePreviewAttributeAmpersands("menu&amp.css"))
        assertEquals("menu&next.svg", decodePreviewAttributeAmpersands("menu&#00038next.svg"))
        assertEquals("menu&next.svg", decodePreviewAttributeAmpersands("menu&#X0026next.svg"))
        for (literal in listOf("menu&amplifier.svg", "menu&amp=label.svg", "menu&#380.svg", "menu&#x26f.svg")) {
            assertEquals(literal, decodePreviewAttributeAmpersands(literal))
        }
    }

    @Test fun collectsAndRendersOnlyActiveLocalStylesheetRelations() {
        val css = "p { color: teal }".toByteArray()
        val attributes = linkedMapOf(
            "space.css" to "rel='  stylesHeet '",
            "combined.css" to "rel='preload\tSTYLESHEET\n' as='style' media='screen' title='Day &amp; Night'",
            "repeated.css" to "rel='stylesheet\r\u000cstylesheet'",
            "alternate.css" to "rel='STYLESHEET\tAlTeRnAtE' title='Other'",
            "disabled.css" to "rel='stylesheet preload' disabled",
            "only-preload.css" to "rel='preload' as='style'",
            "similar.css" to "rel='x-stylesheet'",
            "nbsp.css" to "rel='preload\u00a0stylesheet'",
            "unicode.css" to "rel='\u017ftylesheet'",
            "other-type.css" to "rel='stylesheet preload' type='text/plain'",
            "encoded.css" to "rel='stylesheet altern&#97;te'",
            "overlong-media.css" to "rel='stylesheet preload' media='${"print,".repeat(50)} print'",
            "logo.svg" to "rel='stylesheet icon'",
        )
        val html = "<!doctype html>" + attributes.entries.joinToString("") { (file, attrs) ->
            "<link $attrs href='$file'>"
        }
        val accepted = listOf("space.css", "combined.css", "repeated.css")
        val reads = mutableListOf<String>()
        val loaded = loadStudioWebAssets("site/index.html", html) { path, _ -> reads += path; css }
        assertFalse(loaded.incomplete)
        assertEquals(accepted.map { "site/$it" }, reads)

        // Even if the same files were legitimately loaded elsewhere on the page, discarded
        // link relations must not be rewritten into active stylesheets.
        val all = OfflinePreviewAssets.Builder().apply {
            attributes.keys.filter { it.endsWith(".css") }.forEach { assertTrue(add(it, css)) }
        }.build()
        for (assets in listOf(loaded.assets, all)) {
            val origin = OfflinePreviewOrigin(assets)
            val rendered = (prepareOfflinePreview("site/index.html", html, origin) as OfflinePreviewDocument.Ready).markup
            for (file in attributes.keys) assertEquals(file, file in accepted, "/$file" in rendered)
            assertTrue("media=&quot;screen&quot;" in rendered)
            assertTrue("title=&quot;Day &amp;amp; Night&quot;" in rendered)
            assertFalse("preload" in rendered)
        }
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
