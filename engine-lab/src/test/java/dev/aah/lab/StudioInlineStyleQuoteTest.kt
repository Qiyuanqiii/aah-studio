package dev.aah.lab

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioInlineStyleQuoteTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun htmlAttributeQuotesAreConsumedOnceBeforeCssTokenization() {
        val quotes = listOf("&quot;", "&QUOT;", "&#34;", "&#00034;", "&#x22;", "&#X0022;",
            "&apos;", "&#39;", "&#00039;", "&#x27;", "&#X0027;")
        val html = buildString {
            quotes.forEachIndexed { i, q ->
                append("""<div style="background-image:url(${q}spring&amp;fall-$i.svg$q)"></div>""")
            }
            append("""<div style="background:url('one&amp;quot;layer.svg')"></div>""")
            append("""<div style="background:url('literal&amp;amp;two.svg')"></div>""")
            append("""<style>.local { background:url('raw&quot;name.svg') }</style>""")
            append("""<link rel=stylesheet href="art.css">""")
        }
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="3" height="3"/>"""
        val expected = (quotes.indices.map { "spring&fall-$it.svg" } +
            listOf("one&quot;layer.svg", "literal&amp;two.svg", "raw&quot;name.svg", "sheet&apos;name.svg")).associateWith { svg } +
            ("art.css" to ".local {background:url('sheet&apos;name.svg')}")
        val project = expected.mapKeys { (name, _) -> "site/$name" }
        val root = temporary.newFolder()
        root.resolve("site").mkdir()
        project.forEach { (path, data) -> root.resolve(path).writeText(data) }
        val reads = mutableListOf<String>()
        val live = loadStudioWebAssets("site/index.html", html) { path, limit ->
            reads += path
            root.resolve(path).takeIf { it.isFile }?.inputStream()?.use { it.readStudioWebAsset(limit) }
        }
        assertEquals(project.keys, reads.toSet())
        assertEquals(project.size, reads.size)
        val library = StudioLibrary(temporary.newFolder())
        val saved = library.save("p", "v1", null, SourceInput(project), texts = mapOf("site/index.html" to html))
        val archived = library.openOfflinePreviewAssets(saved, "site/index.html", html)
        for (result in listOf(live, archived)) {
            assertFalse(result.incomplete)
            assertEquals(expected.size, result.assets.count)
            val origin = OfflinePreviewOrigin(result.assets)
            for ((name, body) in expected) {
                val url = origin.documentUrl.substringBeforeLast('/') + "/" + name
                assertEquals(name, body, origin.open(url, "GET", false)?.open()?.bufferedReader()?.use { it.readText() })
            }
        }
    }
}
