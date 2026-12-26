package dev.aah.lab

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import org.junit.Assert.assertEquals
import org.junit.Test

class StudioInlineFenceTest {
    private val literal = SpanStyle(fontFamily = FontFamily.Monospace)

    @Test fun standaloneCommandAndFollowingInstructionsSurviveLiveAndArchivedProseRendering() {
        val command = "./gradlew test"
        val reply = "```$command``` later\r\nNext: **build**."
        for (blocks in listOf(replyBlocks(reply), studioArchivedReplyPages(reply).single())) {
            assertEquals(listOf(ReplyBlock(reply.replace("\r\n", "\n"), false)), blocks)
            val formatted = replyStyles(blocks.single().content, literal)
            assertEquals("$command later\nNext: build.", formatted.text)
            assertEquals(listOf(command, "build"), formatted.spanStyles.map { formatted.text.substring(it.start, it.end) })
            assertEquals(literal, formatted.spanStyles.first().item)
        }
        assertEquals(command, replyStyles(replyBlocks("```$command```").single().content, literal).text)
    }

    @Test fun codeSpanDelimiterMustBeAWholeRunOfMatchingLength() {
        val source = "``` printf '`' `` ``` ; ``x`y`` ; `id` ; ```bad``"
        val styled = replyStyles(replyBlocks(source).single().content, literal)
        assertEquals("printf '`' `` ; x`y ; id ; ```bad``", styled.text)
        assertEquals(listOf("printf '`' ``", "x`y", "id"),
            styled.spanStyles.map { styled.text.substring(it.start, it.end) })
    }

    @Test fun aRealFencedExampleStillDisplaysBacktickSpansAsLiteralCode() {
        val reply = "````md\n```echo hi```\n````\n```   ```"
        val blocks = replyBlocks(reply)
        assertEquals(listOf(ReplyBlock("```echo hi```", true, "md"), ReplyBlock("```   ```", false)), blocks)
        assertEquals("   ", replyStyles(blocks.last().content, literal).text)
    }
}
