package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioArchivedReplyPagingTest {
    @Test fun continuationPagesKeepCodeLiteralAndRestoreProseAfterClosingFence() {
        val code = ("val face = \"🧪\"\n".repeat(620) + "```md\n- **literal**\n```")
        val reply = "Before\r\n````kotlin\r\n$code\r\n````\r\nAfter"
        val pages = studioArchivedReplyPages(reply)
        assertTrue(pages.size > 1)
        assertTrue(pages.drop(1).flatten().any { it.code && "**literal**" in it.content })
        val blocks = pages.flatten()
        assertEquals(listOf("Before", "After"), blocks.filterNot { it.code }.map { it.content })
        assertEquals(code, blocks.filter { it.code }.joinToString("") { it.content })
        assertTrue(pages.all { page -> page.sumOf { it.content.length.coerceAtLeast(1) } <= 8192 })
    }

    @Test fun longUnclosedSingleLineCodeIsNotReparsedAtArtificialPageBoundaries() {
        val code = "abc🧪````- *literal*".repeat(5)
        val pages = studioArchivedReplyPages("```\n$code", 4)
        assertTrue(pages.size > 1)
        assertTrue(pages.flatten().all { it.code })
        assertEquals(code, pages.flatten().joinToString("") { it.content })
        assertFalse(pages.flatten().any { it.content.lastOrNull()?.isHighSurrogate() == true })
    }

    @Test fun denseOrdinaryRepliesNeverComposeMoreThanNinetySixBlocksAtOnce() {
        val reply = (0 until 1_600).joinToString("\n") { index ->
            "Text $index\n```\n${if (index % 5 == 0) "" else "x$index"}\n```"
        }
        val pages = studioArchivedReplyPages(reply)
        assertTrue(pages.isNotEmpty())
        assertTrue("Largest page has ${pages.maxOf { it.size }} blocks", pages.all { it.size in 1..96 })
        assertEquals(1_600, pages.flatten().count { it.code })
        assertEquals(320, pages.flatten().count { it.code && it.content.isEmpty() })
        assertEquals(replyBlocks(reply), pages.flatten())
    }

    @Test fun longCodeSharesTheIntroductionPageAndPreservesEveryPaginatedCharacter() {
        val code = "a".repeat(8_188) + "🧪" + "z".repeat(240)
        val reply = "Begin\n```\n$code\n```\nEnd"
        val pages = studioArchivedReplyPages(reply)
        assertEquals(2, pages.size)
        assertEquals(ReplyBlock("Begin", false), pages.first().first())
        assertTrue("The introduction page must not be stranded", pages.first().any { it.code })
        assertEquals(ReplyBlock("End", false), pages.last().last())
        assertEquals(code, pages.flatten().filter { it.code }.joinToString("") { it.content })
        assertTrue(pages.all { page -> page.size <= 96 && page.sumOf { it.content.length.coerceAtLeast(1) } <= 8192 })
    }

    @Test fun shortAndEmptyRepliesMatchUnpagedRendering() {
        for (text in listOf("", "   ", "plain", "```\n\n```", "one\n```txt\na\n```\ntwo")) {
            assertEquals(listOf(replyBlocks(text)), studioArchivedReplyPages(text))
        }
    }
}
