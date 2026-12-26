package dev.aah.lab

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Test

class StudioReplyRenderingTest {
    private val literal = SpanStyle(fontFamily = FontFamily.Monospace, background = Color.Green)

    @Test fun mixedLineEndingsBlankLinesAndUnclosedFencesPreserveBlockContent() {
        val input = "\n  \r\n说明\r  \n\n　```kotlin\r\n\tval name = \"**源**\"\r\n\r```\r下一段\r\n```text\n"
        assertEquals(listOf(
            ReplyBlock("  \n说明\n  ", false),
            ReplyBlock("\tval name = \"**源**\"\n", true, "kotlin"),
            ReplyBlock("下一段", false),
            ReplyBlock("", true, "text"),
        ), replyBlocks(input))
        assertEquals(emptyList<ReplyBlock>(), replyBlocks("\r\n \t\u00A0\u3000\r"))
        assertEquals(emptyList<ReplyBlock>(), replyBlocks("```\n```"))
        assertEquals(listOf(ReplyBlock("", true)), replyBlocks("```\r\n\r\n```"))
    }

    @Test fun shorterFencesStayLiteralInsideLongerCodeBlock() {
        val content = "```kt\n**literal**\n```"
        assertEquals(listOf(ReplyBlock(content, true, "md")), replyBlocks("````md\n$content\n````"))
    }

    @Test fun equalOrLongerFencesCloseOnlyWithWhitespaceAfterBackticks() {
        val content = "  ``` \tmore text\n````kotlin"
        for (closingFence in listOf("```", "````")) {
            assertEquals(listOf(ReplyBlock(content, true, "text"), ReplyBlock("after", false)),
                replyBlocks("```text\n$content\n\t$closingFence \t\u3000\nafter"))
        }
    }

    @Test fun bulletRewritesKeepInlineStyleRangesAndUnicodeOffsets() {
        val source = "\t* **你好👋** `id🙂` (src/main/Foo.kt)\n - src/test/Fixture.java\n**尾声**"
        val styled = replyStyles(replyBlocks(source).single().content, literal)
        assertEquals("\t•  你好👋 id🙂 (src/main/Foo.kt)\n •  src/test/Fixture.java\n尾声", styled.text)
        assertEquals(listOf("你好👋", "id🙂", "src/main/Foo.kt", "src/test/Fixture.java", "尾声"),
            styled.spanStyles.map { styled.text.substring(it.start, it.end) })
        assertEquals(listOf(SpanStyle(fontWeight = FontWeight.Bold), literal, literal, literal, SpanStyle(fontWeight = FontWeight.Bold)),
            styled.spanStyles.map { it.item })
    }

    @Test fun unmatchedMarkupAndNonAsciiLineSeparatorStayLiteral() {
        val source = "单反引号 `未闭合\n**未闭合\n- 缩进\u2028旁白 \u200D\uD83D"
        val styled = replyStyles(replyBlocks(source).single().content, literal)
        assertEquals("单反引号 `未闭合\n**未闭合\n•  缩进\u2028旁白 \u200D\uD83D", styled.text)
        assertEquals(emptyList<Any>(), styled.spanStyles)
    }
}
