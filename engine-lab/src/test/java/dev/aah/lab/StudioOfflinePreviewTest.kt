package dev.aah.lab

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioOfflinePreviewTest {
    @Test fun identifiesOnlySupportedPathsAndChecksTheContents() {
        assertEquals(OfflinePreviewKind.HTML, OfflinePreviewKind.fromPath("docs/demo.HTML"))
        assertEquals(OfflinePreviewKind.HTML, OfflinePreviewKind.fromPath("docs/demo.HtM"))
        assertEquals(OfflinePreviewKind.SVG, OfflinePreviewKind.fromPath("art/figure.SVG"))
        assertEquals(null, OfflinePreviewKind.fromPath("docs/index.html.txt"))
        assertTrue(prepareOfflinePreview("scene.html", "\uFEFF  <!-- generated -->\n<!DOCTYPE HTML><p>离线</p>") is OfflinePreviewDocument.Ready)
        assertTrue(prepareOfflinePreview("scene.htm", "<head><title>Offline</title></head>") is OfflinePreviewDocument.Ready)
        assertTrue(prepareOfflinePreview("scene.html", "<!-- generated -->plain text") is OfflinePreviewDocument.Unavailable)
        assertTrue(prepareOfflinePreview("scene.html", """{"saved":"<html>"}""") is OfflinePreviewDocument.Unavailable)
        assertTrue(prepareOfflinePreview("scene.html", "<!DOCTYPE htmlx>") is OfflinePreviewDocument.Unavailable)
        assertTrue(prepareOfflinePreview("scene.html", "   ") is OfflinePreviewDocument.Unavailable)
    }

    @Test fun selfContainedPreviewOmitsUnusableLinkedResourcesAndAuthoredHttpDirectives() {
        val withStylesheet = """<!doctype html><link rel="stylesheet" href="style.css"><p>Example</p>"""
        val withPageDirective = """<!doctype html><meta http-equiv="content-language" content="zh"><p>Example</p>"""
        for (source in listOf(withStylesheet, withPageDirective)) {
            val preview = ready("example.html", source)
            assertFalse("style.css" in preview)
            assertFalse("content-language" in preview)
            assertTrue("Example" in preview)
        }
        val plain = """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width">""" +
            """<style>p{color:teal}</style><p>离线</p>"""
        assertTrue(prepareOfflinePreview("example.html", plain) is OfflinePreviewDocument.Ready)
    }

    @Test fun preservesAuthoredHtmlInsideAScriptlessFrame() {
        val source = """<html><style>b{color:teal}</style><b title="A &amp; B">离线图形</b></html>"""
        val document = ready("scene.html", source)
        assertTrue("""<iframe sandbox="" title="HTML 文档" srcdoc="&lt;html&gt;""" in document)
        assertTrue("&lt;b title=&quot;A &amp;amp; B&quot;&gt;离线图形&lt;/b&gt;" in document)
        assertFalse(source in document)
        assertFalse("allow-scripts" in document)
        assertFalse("allow-same-origin" in document)
        for (restriction in listOf("script-src 'none'", "connect-src 'none'", "form-action 'none'",
            "worker-src 'none'", "frame-src 'none'", "base-uri 'none'", "media-src 'none'")) {
            assertTrue(restriction in document)
        }
        assertTrue("style-src 'unsafe-inline'" in document)
    }

    @Test fun preservesSvgAnimationAsAnImageAndRejectsBadXml() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg"><circle cx="5" cy="5" r="4"><animate attributeName="cx" to="25" dur="3s"/></circle></svg>"""
        val document = ready("scene.svg", svg)
        assertTrue("<img src=\"data:image/svg+xml;base64,${Base64.getEncoder().encodeToString(svg.toByteArray())}\"" in document)
        assertFalse("<iframe " in document)
        assertTrue(prepareOfflinePreview("scene.svg", "<svg") is OfflinePreviewDocument.Unavailable)
        assertTrue(prepareOfflinePreview("scene.svg", "<!DOCTYPE svg>$svg") is OfflinePreviewDocument.Unavailable)
        assertTrue(prepareOfflinePreview("scene.svg", "<html></html>") is OfflinePreviewDocument.Unavailable)
    }

    @Test fun utf8SignatureIsAcceptedForStandaloneAndReferencedSvgWithoutChangingItsBytes() {
        val contents = "\uFEFF" + """<?xml version="1.0" encoding="UTF-8"?><svg xmlns="http://www.w3.org/2000/svg"><title>朝日</title></svg>"""
        val bytes = contents.toByteArray()
        val encoded = Base64.getEncoder().encodeToString(bytes)
        assertTrue(ready("art/scene.svg", contents).contains("data:image/svg+xml;base64,$encoded"))
        val web = loadStudioWebAssets("art/index.html", """<!doctype html><img src="scene.svg">""") { path, _ ->
            if (path == "art/scene.svg") bytes else null
        }
        assertFalse(web.incomplete)
        val origin = OfflinePreviewOrigin(web.assets)
        val asset = origin.open(java.net.URI.create(origin.documentUrl).resolve("scene.svg").toString(), "GET", false)
        assertTrue(bytes.contentEquals(checkNotNull(asset).open().use { it.readBytes() }))
        assertTrue(prepareOfflinePreview("scene.svg", "\uFEFF<html/>") is OfflinePreviewDocument.Unavailable)
        assertTrue(prepareOfflinePreview("scene.svg", "\uFEFF<!DOCTYPE svg><svg/>") is OfflinePreviewDocument.Unavailable)
    }

    @Test fun measuresTheWholeUtf8DocumentAtTheByteBoundary() {
        val start = "<html>"
        val end = "</html>"
        val count = MAX_OFFLINE_PREVIEW_BYTES - start.length - end.length
        assertTrue(prepareOfflinePreview("scene.html", start + "x".repeat(count) + end) is OfflinePreviewDocument.Ready)
        val tooLarge = prepareOfflinePreview("scene.html", start + "界".repeat(count / 3 + 1) + end)
        assertTrue(tooLarge is OfflinePreviewDocument.Unavailable)
        assertTrue("1 MiB" in (tooLarge as OfflinePreviewDocument.Unavailable).message)
    }

    private fun ready(path: String, content: String) = (prepareOfflinePreview(path, content) as OfflinePreviewDocument.Ready).markup
}
