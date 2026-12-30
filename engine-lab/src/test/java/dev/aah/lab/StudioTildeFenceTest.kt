package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioTildeFenceTest {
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
