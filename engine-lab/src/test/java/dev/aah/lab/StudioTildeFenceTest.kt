package dev.aah.lab

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class StudioTildeFenceTest {
    @Test fun upToThreeSpacesAllowOpeningAndClosingTildeFencesIndependently() {
        val expected = listOf(ReplyBlock("before", false), ReplyBlock("val x = 1", true, "kt"), ReplyBlock("after", false))
        for (open in 0..3) for (close in 0..3) {
            val reply = "before\n" + " ".repeat(open) + "~~~kt\nval x = 1\n" + " ".repeat(close) + "~~~~ \t\nafter"
            assertEquals("open=$open close=$close", expected, replyBlocks(reply))
        }
    }

    @Test fun tildeExamplesBeyondTheIndentLimitRemainVisible() {
        for (indent in listOf("    ", "     ", "\t", " \t", "   \t", "\u3000")) {
            val reply = "before\n" + indent + "~~~kt\nexample\n" + indent + "~~~\nafter"
            val expected = listOf(ReplyBlock(reply, false))
            assertEquals(expected, replyBlocks(reply))
            assertEquals(expected, studioArchivedReplyPages(reply).single())
        }
    }

    @Test fun indentedTildesInsideCodeSurvivePaginationCopyAndSave() {
        val source = "start\n    ~~~\nval x = 1\n\t~~~\n \t~~~~\nend"
        val reply = "before\n~~~kt\n$source\n   ~~~~\t\nafter"
        assertEquals(listOf(ReplyBlock("before", false), ReplyBlock(source, true, "kt"), ReplyBlock("after", false)),
            replyBlocks(reply))
        val blocks = studioArchivedReplyPages(reply, 12).flatten()
        assertEquals(listOf("before", "after"), blocks.filterNot { it.code }.map { it.content })
        val slices = blocks.filter { it.code }
        assertTrue(slices.last().offset > 0)
        assertEquals(source, slices.joinToString("") { it.content })
        assertTrue(slices.all { it.codeText == source && it.language == "kt" })
        val saved = ByteArrayOutputStream()
        slices.last().writeCodeTo(saved)
        assertArrayEquals(source.encodeToByteArray(), saved.toByteArray())
    }

    @Test fun nonAsciiTrailingWhitespaceDoesNotCloseATildeFence() {
        val source = "~~~\u00a0\n~~~\u3000\nkept"
        assertEquals(listOf(ReplyBlock(source, true), ReplyBlock("after", false)),
            replyBlocks("~~~\n$source\n~~~ \t\nafter"))
    }

    @Test fun documentedMarkdownExampleRemainsOneCopyableCodeBlock() {
        val source = "```kotlin\nval n = 1\n```\n~~~\nstill literal"
        val reply = "Before\r\n~~~~markdown\r\n" + source.replace("\n", "\r\n") + "\r\n~~~~  \r\nAfter"
        val blocks = replyBlocks(reply)
        assertEquals(listOf(false, true, false), blocks.map { it.code })
        assertEquals(listOf("Before", source, "After"), blocks.map { it.content })
        assertEquals("markdown", blocks[1].language)
        val paged = studioArchivedReplyPages(reply, 8).flatten().filter { it.code }
        assertTrue(paged.size > 1)
        assertEquals(source, paged.joinToString("") { it.content })
        assertTrue(paged.all { it.codeText == source && it.language == "markdown" })
    }

    @Test fun closingFencesCannotSwitchMarkerOrHaveTrailingInfo() {
        val source = "~~~~not a closer\n`````\n~~~"
        assertEquals(source, replyBlocks("~~~~js\n$source\n~~~~~\nafter").first().codeText)
        val backtick = replyBlocks("```text\n~~~\n```").single()
        assertTrue(backtick.code)
        assertEquals("~~~", backtick.codeText)
    }

    @Test fun shortInlineAndUnclosedFencesDoNotLoseText() {
        assertFalse(replyBlocks("a ~~~ marker\n~~").single().code)
        val literal = replyBlocks("~~~python\nprint(42)\n```").single()
        assertTrue(literal.code)
        assertEquals("print(42)\n```", literal.content)
    }
}
