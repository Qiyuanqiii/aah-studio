package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioMessageActionTest {
    @Test fun onlyAnExplicitFollowUpCanSendAQuote() {
        val message = StudioMessage("答复", false)
        assertEquals("", studioInstruction("   ", message))
        assertEquals("继续", studioInstruction("  继续\n", null))
        assertEquals("继续\n\n引用 AAH 的回复（仅作上下文）：\n> 答复", studioInstruction("  继续  ", message))
    }

    @Test fun everyQuotedLineStaysInsideTheBlock() {
        val quote = StudioMessage("第一行\r\n\r最后一行", true).asQuote()
        val result = studioInstruction("新问题", quote)
        assertTrue(result.startsWith("新问题\n\n引用我之前的消息"))
        assertTrue(result.endsWith("> 第一行\n> \n> 最后一行"))
    }

    @Test fun longReplyIsExplicitlyExcerptedWithoutSplittingEmojiOrChangingOriginal() {
        val message = StudioMessage("a".repeat(2047) + "🍊" + "b".repeat(20000), false)
        val quote = message.asQuote()
        assertTrue(quote.isExcerpt)
        assertTrue(quote.text.endsWith("（仅引用前段）"))
        assertFalse(quote.text.any { it.isSurrogate() })
        assertTrue(message.text.endsWith("b".repeat(20000)))
        assertEquals("a".repeat(35), StudioMessage("a".repeat(35) + "🍊", true).suggestedTitle())
    }

    @Test fun credentialsDoNotReenterTheDraftThroughQuotes() {
        val quote = StudioMessage("Bearer demo-secret\nsk-example123", false).asQuote()
        assertEquals("[credential]\n[credential]", quote.text)
    }

    @Test fun followUpRemainsTheSessionTitleAndTheQuoteIsInTheModelInput() {
        val scope = StudioTaskScope(TaskMode.CODE, null, "https://example.test", "model")
        val instruction = studioInstruction("请解释", StudioMessage("来自上文的内容", false))
        val record = nextStudioTurn(scope, instruction, null)
        assertEquals("请解释", record.sessionTitle)
        assertEquals(instruction, record.task)
        assertTrue(record.task.contains("> 来自上文的内容"))
    }
}
