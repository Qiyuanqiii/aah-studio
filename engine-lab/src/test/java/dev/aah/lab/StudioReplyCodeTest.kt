package dev.aah.lab

import androidx.compose.ui.graphics.Color
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class StudioReplyCodeTest {
    @Test fun languageTagsAreLocalToEachFenceAndIgnoreAttributes() {
        val blocks = replyBlocks("``` kt title=demo.kt\nfun main() {}\n```\n说明\n```JS\nconst a = 1")
        assertEquals(listOf("kt", "", "JS"), blocks.map { it.language })
        assertEquals("Kotlin", blocks.first().codeLanguage())
        assertEquals("JavaScript", blocks.last().codeLanguage())
        assertEquals("const a = 1", blocks.last().content)
    }

    @Test fun unlabelledBlocksUseConservativeContentHints() {
        fun detect(code: String) = ReplyBlock(code, true).codeLanguage()
        assertEquals("Kotlin", detect("package sample\n\nprivate fun main() = Unit"))
        assertEquals("Python", detect("def hello():\n    print('hello')"))
        assertEquals("JSON", detect("{\n  \"answer\": 42\n}"))
        assertEquals("代码", detect("just a sentence"))
        assertEquals("纯文本", ReplyBlock("val a = 2", true, "text").codeLanguage())
    }

    @Test fun largeCodeRemainsOneCopyTargetAcrossArchiveSections() {
        val body = "  val text = \"🧪 **literal**\"\n".repeat(420)
        val pages = studioArchivedReplyPages("前言\n```kotlin\n$body\n```\n结尾")
        val slices = pages.flatten().filter { it.code }
        assertTrue(slices.size > 1)
        assertEquals(body, slices.joinToString("") { it.content })
        assertEquals(body, slices.first().codeText)
        assertTrue(slices.all { it.codeText === slices.first().codeText && it.codeLanguage() == "Kotlin" })
        assertEquals("前言", pages.first().first().content)
        assertEquals("结尾", pages.last().last().content)
        val lines = StudioCodeLines(body)
        val breaks = studioCodeBreaks(body)
        for (slice in slices) {
            val inline = studioCodeBreaks(slice.content)
            for (offset in inline.dropLast(1)) {
                val anchor = slice.offset + offset
                val fullscreen = studioCodePageAt(breaks, anchor)
                assertTrue(anchor in breaks[fullscreen] until breaks[fullscreen + 1])
                assertEquals(offset, inline[studioCodePageAt(inline, anchor - slice.offset)])
            }
            assertEquals(slice.content, body.substring(slice.offset, slice.offset + slice.content.length))
            assertEquals(body.take(slice.offset).count { it == '\n' }, lines.cursorAt(slice.offset).lineBreaks)
        }
    }

    @Test fun plainTextKeepsBoundedPagesAndSurrogatePairs() {
        val text = "abc🧪def".repeat(10)
        val pages = studioArchivedReplyPages(text, 4)
        assertTrue(pages.all { it.single().content.length <= 4 && !it.single().content.last().isHighSurrogate() })
        assertEquals(text, pages.joinToString("") { it.single().content })
    }

    @Test fun denseCodeAndUnclosedLongLinesStayBoundedInAllViews() {
        val short = (0 until 1600).joinToString("\n") { "```kt\nval n = $it\n```" }
        val pages = studioArchivedReplyPages(short)
        assertTrue(pages.all { page -> page.size in 1..96 && page.sumOf { it.content.length } <= 8192 })
        assertEquals(1600, pages.flatten().size)
        assertTrue(pages.flatten().all { it.codeLanguage() == "Kotlin" })

        val line = "x".repeat(1023) + "🧪" + "y".repeat(220_000)
        for (body in listOf(line, line + "\n" + "y\n".repeat(40))) {
            val blocks = studioArchivedReplyPages("```js\n$body").flatten()
            assertTrue(blocks.all { it.code && it.content.length <= 8192 && it.codeText == body })
            assertEquals(body, blocks.joinToString("") { it.content })
            assertEquals("x".repeat(1023), studioCodePreview(blocks.first().content))
            assertEquals("x".repeat(1023), studioCodePreview(body))
            val breaks = studioCodeBreaks(body)
            assertEquals(body, breaks.zipWithNext { a, b ->
                assertTrue(b - a in 1..2048)
                assertFalse(body[b - 1].isHighSurrogate())
                body.substring(a, b)
            }.joinToString(""))
            val continued = blocks[1]
            assertTrue(StudioCodeLines(body).cursorAt(continued.offset).column > 1)
        }
    }

    @Test fun foldAtTheLineAndCharacterThresholdsWithoutCuttingAnEmoji() {
        val lines = (1..16).joinToString("\n")
        assertNull(studioCodePreview(lines))
        assertEquals((1..7).joinToString("\n"), studioCodePreview(lines + "\n17"))
        assertNull(studioCodePreview("a".repeat(1024)))
        assertEquals("a".repeat(1024), studioCodePreview("a".repeat(1025)))
        val pair = "x".repeat(2047) + "🧪"
        assertEquals(listOf(0, 2047, 2049), studioCodeBreaks(pair))
        assertEquals(0, studioCodePageAt(studioCodeBreaks(""), 0))
        assertEquals(1, studioCodePageAt(studioCodeBreaks(pair), 2047))
    }

    @Test fun denseNewlinesStaySelectableAcrossBoundedCodePages() {
        val body = "\n".repeat(5000) + "val end = 1\n"
        val sections = studioCodeBreaks(body).zipWithNext { first, end -> body.substring(first, end) }
        assertTrue(sections.all { it.isNotEmpty() && it.count { char -> char == '\n' } <= 256 })
        assertEquals(body, sections.joinToString(""))
        assertEquals("\n".repeat(256), sections.first())
    }

    @Test fun replyHighlightingRespectsKotlinAndJavaCommentBoundaries() {
        val source = "/* a\n/* b */ return 0; */"
        fun tokens(language: String) = replyCodeText(source, language, Color.Blue, Color.Green, Color.Gray)
            .spanStyles.map { source.substring(it.start, it.end) }
        assertEquals(listOf(source), tokens("Kotlin"))
        assertEquals(listOf(source), tokens("Gradle Kotlin DSL"))
        assertEquals(listOf("/* a\n/* b */", "return", "0"), tokens("Java"))
        val escaped = "val `/* no comment */` = \"// literal\""
        val styled = replyCodeText(escaped, "Kotlin", Color.Blue, Color.Green, Color.Gray)
        assertEquals(listOf(Color.Blue, Color.Green), styled.spanStyles.map { it.item.color })
        assertEquals(escaped, styled.text)
    }

    @Test fun tokenColorsNeverChangeTheCopiedText() {
        for ((language, snippet) in listOf(
            "Python" to "return '# hi' # note",
            "JavaScript" to "const name = \"//abc\"; // note",
            "SQL" to "SELECT '--text' -- note",
            "Kotlin" to "val msg = \"🧪\" // note",
            "Gradle" to "return '// literal' /* note */",
            "Groovy" to "return \"/* literal */\" // note",
        )) {
            val styled = replyCodeText(snippet, language, Color.Blue, Color.Green, Color.Gray)
            assertEquals(snippet, styled.text)
            assertEquals(listOf(Color.Blue, Color.Green, Color.Gray), styled.spanStyles.map { it.item.color })
        }
    }

    @Test fun tomlStaysPlainAcrossPagesWithoutChangingCopyOrExport() {
        for (delimiter in listOf("\"\"\"", "'''")) {
            // The continuation opens with a # inside the string, not a TOML comment.
            val first = "message = $delimiter".padEnd(31, 'x') + "\n"
            val body = first + "# 星\nlast$delimiter # outside\npath = 'C:\\' # maintainer's note"
            val fence = "~~~libs.versions.toml\n$body\n~~~"
            val pages = studioArchivedReplyPages(fence, segmentChars = 32).flatten()
            val continuation = pages.first { it.offset == first.length }
            assertTrue(continuation.content.startsWith("# 星"))
            for (block in replyBlocks(fence) + pages) {
                assertEquals("TOML", block.codeLanguage())
                val styled = replyCodeText(block.content, block.codeLanguage(), Color.Blue, Color.Green, Color.Gray)
                assertEquals(block.content, styled.text)
                assertTrue(styled.spanStyles.isEmpty())
            }
            assertEquals(body, continuation.codeText)
            assertEquals("AAH-code.toml", continuation.codeFileName())
            val saved = ByteArrayOutputStream().also { continuation.writeCodeTo(it) }
            assertArrayEquals(body.encodeToByteArray(), saved.toByteArray())
        }
    }

    @Test fun configurationValuesAndProGuardOptionsAreNotComments() {
        fun comments(language: String, text: String): List<String> {
            val styled = replyCodeText(text, language, Color.Blue, Color.Green, Color.Gray)
            assertEquals(text, styled.text)
            return styled.spanStyles.filter { it.item.color == Color.Gray }.map { text.substring(it.start, it.end) }
        }
        assertTrue(comments("Properties", "url=https://example.test/path#fragment").isEmpty())
        assertEquals(listOf("# note"), comments("ProGuard", "-keep class demo.** { *; } # note"))
    }
}
