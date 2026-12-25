package dev.aah.lab

import androidx.compose.ui.graphics.Color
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
        val pages = replyPages("前言\n```kotlin\n$body\n```\n结尾")
        assertEquals(3, pages.size)
        assertEquals(ReplyBlock(body, true, "kotlin"), pages[1].single())
        assertEquals("前言", pages.first().single().content)
        assertEquals("结尾", pages.last().single().content)
    }

    @Test fun plainTextKeepsBoundedPagesAndSurrogatePairs() {
        val text = "abc🧪def".repeat(10)
        val pages = replyPages(text, 4)
        assertTrue(pages.all { it.single().content.length <= 4 && !it.single().content.last().isHighSurrogate() })
        assertEquals(text, pages.joinToString("") { it.single().content })
    }

    @Test fun tokenColorsNeverChangeTheCopiedText() {
        for ((language, snippet) in listOf(
            "Python" to "return '# hi' # note",
            "JavaScript" to "const name = \"//abc\"; // note",
            "SQL" to "SELECT '--text' -- note",
            "Kotlin" to "val msg = \"🧪\" // note",
        )) {
            val styled = replyCodeText(snippet, language, Color.Blue, Color.Green, Color.Gray)
            assertEquals(snippet, styled.text)
            assertEquals(listOf(Color.Blue, Color.Green, Color.Gray), styled.spanStyles.map { it.item.color })
        }
    }
}
