package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class StudioCssAssetTokensTest {
    private val svg = """<svg xmlns="http://www.w3.org/2000/svg"><rect width="4" height="4"/></svg>"""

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
