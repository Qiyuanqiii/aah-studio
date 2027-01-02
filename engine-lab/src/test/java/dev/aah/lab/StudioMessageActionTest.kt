package dev.aah.lab

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioMessageActionTest {
    @get:Rule val folders = TemporaryFolder()

    @Test fun copyShareAndQuoteUseOnlyTheMatchingCompleteReply() = runBlocking {
        val scope = StudioTaskScope(TaskMode.CODE, null, "https://fixture.invalid", "model")
        val dir = folders.newFolder()
        val file = File(dir, "studio-task.json")
        val store = StudioTaskStore(file)
        val body = "文".repeat(19_996) + "🧪结尾"
        val preview = body.take(STUDIO_PREVIEW_CHARS)
        val run = StudioTaskExecution(store, StudioTaskRecord(scope, "test"))
        run.start()
        run.complete(body, scope)
        val turn = run.record
        val source = StudioConversationSource(StudioTaskStore(file), scope, turn.sessionId, turn.changeId)
        assertNull(studioActionMessage(preview, false, null, awaitingRecord = true))
        assertNull(studioActionMessage("short checkpoint", false, null, awaitingRecord = true))
        assertNull(studioActionMessage(preview, false, null))
        val other = StudioConversationSource(store, scope, "another", turn.changeId)
        assertTrue(loadStudioReply(other).unavailable)
        val wrongTurn = StudioConversationSource(store, scope, turn.sessionId, "another")
        assertTrue(loadStudioReply(wrongTurn).unavailable)
        val record = dir.resolve("studio-conversation-display-v1").walkTopDown()
            .single { it.name == studioDigest(turn.changeId) + ".json" }
        val original = record.readText()
        record.writeText("{")
        val failed = loadStudioReply(source)
        assertTrue(failed.unavailable)
        assertNull(studioActionMessage(preview, false, failed.page, awaitingRecord = true))
        record.writeText(original)
        val saved = loadStudioReply(source)
        assertFalse(saved.unavailable)
        val message = requireNotNull(studioActionMessage(preview, false, saved.page, awaitingRecord = true))
        assertEquals(body, message.transferText)
        assertTrue(message.asQuote().isExcerpt)
        assertTrue(message.asQuote().text.startsWith(body.take(2048)))
        assertEquals(body, message.text)
    }

    @Test fun compactedReplyIsReadableInFullButNeverSentAsAnOversizedAndroidExtra() = runBlocking {
        val scope = StudioTaskScope(TaskMode.CODE, null, "https://fixture.invalid", "model")
        val store = StudioTaskStore(File(folders.newFolder(), "studio-task.json"))
        val run = StudioTaskExecution(store, StudioTaskRecord(scope, "test"))
        run.start()
        val original = "x".repeat(220_000) + "end"
        run.complete(original, scope)
        val turn = run.record
        assertNull(turn.reply())
        val source = StudioConversationSource(store, scope, turn.sessionId, turn.changeId)
        val message = requireNotNull(studioActionMessage("", false, loadStudioReply(source).page, awaitingRecord = true))
        assertEquals(original, message.text)
        assertNull(message.transferText)
        assertTrue(message.asQuote().isExcerpt)
        assertEquals(original, studioArchivedMessageBreaks(message.text).zipWithNext { start, end ->
            message.text.substring(start, end)
        }.joinToString(""))
    }

    @Test fun editingAndCopyingUseTheRedactedPromptPastTheActivityCutoff() {
        val prompt = "a".repeat(STUDIO_PREVIEW_CHARS) + " Bearer do-not-share\nend"
        val message = requireNotNull(studioActionMessage(prompt.take(STUDIO_PREVIEW_CHARS), true, prompt))
        assertEquals("a".repeat(STUDIO_PREVIEW_CHARS) + " [credential]\nend", message.text)
        assertEquals(message.text, message.transferText)
        assertNull(studioActionMessage(prompt.take(STUDIO_PREVIEW_CHARS), true, null))
    }

    @Test fun onlyAnExplicitFollowUpCanSendAQuote() {
        val message = StudioMessage("答复", false)
        assertEquals("", studioInstruction("   ", message))
        assertEquals("继续", studioInstruction("  继续\n", null))
        assertEquals("继续\n\n引用 AAH 的回复（仅作上下文）：\n> 答复", studioInstruction("  继续  ", message))
    }

    @Test fun selectedRangeKeepsRoleAndWhitespaceButNeverSendsUnselectedTextOrTurnId() {
        val source = StudioMessage("before  first\n second 🟣  after", fromUser = true, sourceTurn = "test-turn-id")
        val selected = "  first\n second 🟣  "
        val quote = requireNotNull(source.selectedQuote(selected))
        assertEquals(selected, quote.text)
        assertEquals(source.sourceTurn, quote.sourceTurn)
        assertTrue(quote.fromUser && quote.isSelection)
        assertEquals("", studioInstruction("", quote))
        assertEquals("Why?\n\n引用我之前的消息（仅作上下文）：\n>   first\n>  second 🟣  ", studioInstruction("Why?", quote))
        assertEquals("before  first\n second 🟣  after", source.text)
        assertFalse(source.asQuote().isSelection)
    }

    @Test fun wholeQuoteKeepsTheSameIndentationAndLineEndingsAsSelectingAll() {
        val source = StudioMessage("    if ready:\r\n\t显示('🍊')  \r\n    完成()\r\n", false, sourceTurn = "turn-1")
        val quote = source.asQuote()
        assertEquals(source, quote)
        assertEquals(quote.copy(isSelection = true), source.selectedQuote(source.text))
        val draft = StudioDraft("解释", quote)
        assertEquals(draft, StudioDraft.decode(draft.encode()))
        assertTrue(studioInstruction(draft.text, quote).endsWith(">     if ready:\n> \t显示('🍊')  \n>     完成()\n> "))
    }

    @Test fun whitespaceOnlyMessageStillProducesAnEmptyQuote() {
        assertEquals("", StudioMessage(" \t\r\n ", false).asQuote().text)
    }

    @Test fun wholeQuoteCountsLeadingWhitespaceBeforeCuttingAtTheEmojiBoundary() {
        val prefix = "\t" + "a".repeat(2045)
        val full = prefix + "🍊"
        val exact = StudioMessage(full, false).asQuote()
        assertFalse(exact.isExcerpt)
        assertEquals(full, exact.text)

        val marker = "\n…（仅引用前段）"
        val over = StudioMessage(full + "尾", false).asQuote()
        assertTrue(over.isExcerpt)
        assertEquals(full + marker, over.text)
        assertEquals(prefix + "a" + marker, StudioMessage(prefix + "a🍊", false).asQuote().text)
    }

    @Test fun credentialFilteringAndHardSelectionLimitDoNotReplaceSelectionWithAnImplicitWholeQuote() {
        val source = StudioMessage("x".repeat(30_000), fromUser = false)
        assertNull(source.selectedQuote(""))
        assertNull(source.selectedQuote("  \n "))
        assertNull(source.selectedQuote("x".repeat(QUOTE_LIMIT - 1) + "🟣"))
        assertEquals("x".repeat(QUOTE_LIMIT - 2) + "🟣",
            source.selectedQuote("x".repeat(QUOTE_LIMIT - 2) + "🟣")?.text)
        assertEquals("[credential]", source.selectedQuote("Bearer invisible")?.text)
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
