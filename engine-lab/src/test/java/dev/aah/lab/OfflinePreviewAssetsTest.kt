package dev.aah.lab

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflinePreviewAssetsTest {
    private val style = "b { color: #336699; }".toByteArray()
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+kR/8AAAAASUVORK5CYII=",
    )
    private val svg = """<svg xmlns="http://www.w3.org/2000/svg"><rect width="1" height="1"/></svg>""".toByteArray()

    @Test fun servesApprovedAssetsAtTheirEncodedRelativePathsOnly() {
        val assets = OfflinePreviewAssets.Builder().apply {
            assertTrue(add("style/主题 + 蓝.css", style))
            assertTrue(add("assets/marker.png", png))
            assertTrue(add("assets/vector.svg", svg))
        }.build()
        val origin = OfflinePreviewOrigin(assets)
        val base = origin.documentUrl.substringBeforeLast('/')
        val css = origin.open("$base/style/%E4%B8%BB%E9%A2%98%20+%20%E8%93%9D.css?v=1", "GET", false)
        assertEquals(OfflinePreviewAssetKind.CSS, css?.kind)
        assertArrayEquals(style, css?.open()?.use { it.readBytes() })
        val image = origin.open("$base/assets/marker.png", "GET", false)
        assertEquals(OfflinePreviewAssetKind.PNG, image?.kind)
        assertArrayEquals(png, image?.open()?.use { it.readBytes() })
        val graph = origin.open("$base/assets/vector.svg", "GET", false)
        assertEquals(OfflinePreviewAssetKind.SVG, graph?.kind)
        assertArrayEquals(svg, graph?.open()?.use { it.readBytes() })
    }

    @Test fun deniesUnapprovedOriginsActionsAndPaths() {
        val assets = OfflinePreviewAssets.Builder().apply {
            assertTrue(add("theme/blue.css", style))
        }.build()
        val origin = OfflinePreviewOrigin(assets)
        val other = OfflinePreviewOrigin(assets)
        val base = origin.documentUrl.substringBeforeLast('/')
        val otherBase = other.documentUrl.substringBeforeLast('/')
        assertNotEquals(base, otherBase)
        assertNull(origin.open("$otherBase/theme/blue.css", "GET", false))
        assertNull(origin.open("$base/theme/blue.css", "POST", false))
        assertNull(origin.open("$base/theme/blue.css", "GET", true))
        assertNull(origin.open("${origin.origin}/theme/blue.css", "GET", false))
        assertNull(origin.open("$base/theme%2Fblue.css", "GET", false))
        assertNull(origin.open("$base/theme/%2e/blue.css", "GET", false))
        assertNull(origin.open("$base/theme/BLUE.css", "GET", false))
        assertNull(origin.open("$base/theme/missing.css", "GET", false))
    }

    @Test fun isImmutableAndFailedResourcesDoNotEnterTheIndex() {
        val source = style.copyOf()
        val builder = OfflinePreviewAssets.Builder()
        assertTrue(builder.add("theme.css", source))
        val snapshot = builder.build()
        source.fill(0)
        assertTrue(builder.add("local.png", png))
        assertFalse(builder.add("renamed.png", style))
        assertFalse(builder.add("renamed.webp", png))
        assertFalse(builder.add("renamed.svg", "<html></html>".toByteArray()))
        assertFalse(builder.add("bad.css", byteArrayOf(0)))
        assertFalse(builder.accepts(".git/read.css"))
        assertFalse(builder.accepts("docs/../parent.css"))
        assertFalse(builder.accepts("dir//image.png"))
        assertFalse(builder.accepts("remote.html"))
        assertFalse(builder.accepts("theme.css"))
        val origin = OfflinePreviewOrigin(snapshot)
        val base = origin.documentUrl.substringBeforeLast('/')
        assertArrayEquals(style, origin.open("$base/theme.css", "GET", false)?.open()?.use { it.readBytes() })
        assertNull(origin.open("$base/local.png", "GET", false))
    }

    @Test fun refusesOversizeAndExcessEntriesBeforeOpening() {
        val builder = OfflinePreviewAssets.Builder()
        assertFalse(builder.accepts("too-big.css", (OfflinePreviewAssetKind.CSS.maxBytes + 1).toLong()))
        assertFalse(builder.accepts("zero.css", 0))
        repeat(MAX_OFFLINE_PREVIEW_ASSET_ENTRIES) { i ->
            assertTrue(builder.add("style/$i.css", style))
        }
        assertFalse(builder.accepts("extra.css"))
        assertEquals(MAX_OFFLINE_PREVIEW_ASSET_ENTRIES, builder.build().count)
        assertEquals(MAX_OFFLINE_PREVIEW_ASSET_BYTES - style.size * MAX_OFFLINE_PREVIEW_ASSET_ENTRIES, builder.remainingBytes)

        val sizeBound = OfflinePreviewAssets.Builder()
        val largeImage = png.copyOf(OfflinePreviewAssetKind.PNG.maxBytes)
        assertTrue(sizeBound.add("one.png", largeImage))
        assertTrue(sizeBound.add("two.png", largeImage))
        assertFalse(sizeBound.accepts("three.png", largeImage.size.toLong()))
        assertFalse(sizeBound.add("three.png", largeImage))
    }

    @Test fun documentCspAllowsOnlyTheActiveSnapshotForCssAndImages() {
        val populated = OfflinePreviewAssets.Builder().apply { assertTrue(add("theme.css", style)) }.build()
        val origin = OfflinePreviewOrigin(populated)
        val html = """<!doctype html><link rel="stylesheet" href="./theme.css"><p>Offline</p>"""
        val wrapped = (prepareOfflinePreview("demo.html", html, origin) as OfflinePreviewDocument.Ready).markup
        assertTrue("style-src 'unsafe-inline' ${origin.origin};" in wrapped)
        assertTrue("img-src data: ${origin.origin};" in wrapped)
        assertTrue("script-src 'none'" in wrapped)
        assertTrue("connect-src 'none'" in wrapped)
        assertTrue("frame-src 'none'" in wrapped)
        assertTrue("${origin.origin}/_preview/theme.css" in wrapped)
        val missing = readyWith("demo.html",
            """<html><link rel="stylesheet" href="missing.css"><p>Still visible</p></html>""", origin)
        assertFalse("missing.css" in missing)
        assertTrue("Still visible" in missing)
        val otherMarkup = readyWith("demo.html",
            """<html><link rel="icon" href="theme.css"><meta name="viewport" content="width=device-width"><p>Local</p></html>""", origin)
        assertFalse("/_preview/theme.css" in otherMarkup)
        assertTrue("width=device-width" in otherMarkup)
        val absent = OfflinePreviewOrigin(OfflinePreviewAssets.Empty)
        assertFalse(absent.servesAssets)
        assertFalse(absent.origin in (prepareOfflinePreview("demo.html", html, absent) as OfflinePreviewDocument.Ready).markup)
        assertFalse(origin.origin in (prepareOfflinePreview("demo.svg", svg.decodeToString(), origin) as OfflinePreviewDocument.Ready).markup)
    }

    private fun readyWith(path: String, text: String, origin: OfflinePreviewOrigin): String =
        (prepareOfflinePreview(path, text, origin) as OfflinePreviewDocument.Ready).markup
}
