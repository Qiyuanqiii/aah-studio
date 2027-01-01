package dev.aah.lab

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioCssAssetTokensTest {
    private val svg = """<svg xmlns="http://www.w3.org/2000/svg"><rect width="4" height="4"/></svg>"""

    @Test fun leadingBomDoesNotHideFirstImportInLinkedOrNestedStylesheets() {
        val html = """<link rel="preload STYLESHEET" href="styles/a&amp;b.css">"""
        val outer = "\uFEFF@import \"theme.css\";/* url(comment.svg) */".toByteArray()
        val inner = "\uFEFF@import 'colors.css';p{content:'\\'url(quoted.svg)';background:url(logo.svg)}".toByteArray()
        val seen = mutableListOf<String>()
        val result = loadStudioWebAssets("index.html", html) { name, _ ->
            seen += name
            when (name) {
                "styles/a&b.css" -> outer
                "styles/theme.css" -> inner
                "styles/colors.css" -> "body{}".toByteArray()
                "styles/logo.svg" -> svg.toByteArray()
                else -> null
            }
        }
        assertEquals(listOf("styles/a&b.css", "styles/theme.css", "styles/colors.css", "styles/logo.svg"), seen)
        assertFalse(result.incomplete)
        assertArrayEquals(outer, result.assets.asset("styles/a&b.css")?.open()?.readBytes())
        assertArrayEquals(inner, result.assets.asset("styles/theme.css")?.open()?.readBytes())
    }

    @Test fun compactQuotedImportsResolveRelativeToEachStylesheet() {
        val html = """<style>@import"css/site.css";/* @import'comment.css'; */</style>"""
        val theme = """@IMPORT"../palette.css";p::before{content:'@import"caption.css"'}"""
        val palette = "body{color:navy}".toByteArray()
        val files = mapOf(
            "demo/css/site.css" to """@import'theme/dark.css';@imported"typo.css";""".toByteArray(),
            "demo/css/theme/dark.css" to theme.toByteArray(),
            "demo/css/palette.css" to palette,
        )
        val seen = mutableListOf<String>()
        val result = loadStudioWebAssets("demo/index.html", html) { name, _ ->
            seen += name
            files[name]
        }
        assertEquals(files.keys.toList(), seen)
        assertFalse(result.incomplete)
        assertArrayEquals(palette, result.assets.asset("css/palette.css")?.open()?.readBytes())

        val missing = loadStudioWebAssets("demo/index.html", html) { name, _ ->
            if (name == "demo/css/palette.css") null else files[name]
        }
        assertTrue(missing.incomplete)
    }

    @Test fun embeddedOrRepeatedBomRemainsPartOfACssName() {
        val html = "<link rel=stylesheet href='site.css'><style>\uFEFF@import 'inline.css';</style>" +
            "<i style='\uFEFFurl(attribute.svg)'></i>"
        val seen = mutableListOf<String>()
        val result = loadStudioWebAssets("index.html", html) { name, _ ->
            seen += name
            "\uFEFF\uFEFF@import 'second.css';p{background:\uFEFFurl(embedded.svg)}".toByteArray()
        }
        assertEquals(listOf("site.css"), seen)
        assertFalse(result.incomplete)
    }

    @Test fun readsOnlyActualCssReferencesAcrossAllThreeStyleSources() {
        val css = """
            @import "theme.css";
            .quote::before { content: "said \"url(not-a-file.svg)\" /*"; }
            .quote::after { content: '@import "example.css"; url(literal.svg)'; }
            /* real comment with " and url(also-not-a-file.svg) */
            .real { background-image: URL('logo.svg'); }
        """.trimIndent()
        val styles = listOf(
            "<style>$css</style>" to emptyList(),
            """<i style="--caption:'/* url(literal.svg)'; background:url(logo.svg)"></i>""" to emptyList(),
            "<link rel=stylesheet href='site.css'>" to listOf("site.css"),
        )
        for ((html, prefix) in styles) {
            val names = mutableListOf<String>()
            val result = loadStudioWebAssets("index.html", html) { name, _ ->
                names += name
                when (name) {
                    "site.css" -> css.toByteArray()
                    "theme.css" -> "body{}".toByteArray()
                    "logo.svg" -> svg.toByteArray()
                    else -> null
                }
            }
            val expected = if (html.startsWith("<i ")) listOf("logo.svg") else prefix + listOf("theme.css", "logo.svg")
            assertEquals(expected, names)
            assertFalse(result.incomplete)
        }
    }

    @Test fun quotedLineContinuationDoesNotExposeLiteralUrls() {
        for (newline in listOf("\n", "\r\n", "\r", "\u000c")) {
            val css = "p::before{content:'one\\${newline}url(literal.svg)';} p{background:url(real.svg)}"
            val seen = mutableListOf<String>()
            val result = loadStudioWebAssets("index.html", "<style>$css</style>") { name, _ ->
                seen += name
                svg.toByteArray()
            }
            assertEquals(listOf("real.svg"), seen)
            assertFalse(result.incomplete)
        }
    }
}
