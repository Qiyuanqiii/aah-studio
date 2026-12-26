package dev.aah.lab

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioTaskTimelineUiTest {
    @get:Rule val root = TemporaryFolder()

    @Test fun jumpAppearsOnlyOutsideTheFollowMargin() {
        assertFalse(studioAwayFromTail(Int.MAX_VALUE, 0, 64))
        assertFalse(studioAwayFromTail(0, 0, 64))
        assertFalse(studioAwayFromTail(1000, 936, 64))
        assertTrue(studioAwayFromTail(1000, 935, 64))
        assertFalse(studioAwayFromTail(500, 800, 64))
    }

    @Test fun archivedAndUnchangedTextDoNotSignalNewReplies() {
        val first = StudioReplyUpdate(false, "摘要")
        assertFalse(StudioReplyUpdate(false, "归档全文").addsReplyAfter(first))
        val streaming = StudioReplyUpdate(true, "部分回答")
        assertFalse(streaming.addsReplyAfter(streaming))
        assertFalse(StudioReplyUpdate(false, "部分回答").addsReplyAfter(streaming))
        assertFalse(StudioReplyUpdate(true, "  ").addsReplyAfter(streaming))
    }

    @Test fun streamingAndFinalOnlyAnswersSignalNewContent() {
        val start = StudioReplyUpdate(true, "")
        val first = StudioReplyUpdate(true, "第一行")
        val last = StudioReplyUpdate(false, "第一行\n第二行")
        assertTrue(first.addsReplyAfter(start))
        assertTrue(first.copy(text = "第一行\n第二").addsReplyAfter(first))
        assertTrue(last.addsReplyAfter(first))
        assertTrue(last.addsReplyAfter(start))
    }

    @Test fun compactedAnswerMarksOnlyTheReaderWhoSawTheLiveTurnAwayFromTheTail() {
        val scope = StudioTaskScope(TaskMode.CODE, null, "https://example.test/responses", "model")
        val store = StudioTaskStore(root.root.resolve("tasks.json"))
        val task = store.start(StudioTaskRecord(scope, "question"))
        val body = "a".repeat(220_000)
        val done = store.saveDisplayedCompletion(task.complete(body, scope), body)
        assertNull(done.reply())
        val start = StudioReplyUpdate(true, "")
        val waiting = StudioReplyUpdate(false, done.reply().orEmpty(), awaitingSavedReply = true)
        val saved = StudioReplyUpdate(false, checkNotNull(store.conversationReply(scope, done.sessionId, done.changeId)))
        val reader = StudioReplyNotice(start)
        assertFalse(reader.update(true, start))
        assertFalse(reader.update(true, waiting))
        assertTrue(reader.update(true, saved))
        assertTrue(reader.update(true, saved))
        assertFalse(reader.update(false, saved))
        assertFalse(reader.update(true, saved))
        assertFalse(StudioReplyNotice(waiting).update(true, saved))
        val atTail = StudioReplyNotice(start)
        assertFalse(atTail.update(false, saved))
        assertFalse(atTail.update(true, saved))
    }

    @Test fun aPreviewCannotHideAnArchivedSuffixOrRepublishAnUnchangedDraft() {
        val draft = StudioReplyUpdate(true, "first", requestId = 1)
        val pending = StudioReplyUpdate(false, "fir", awaitingSavedReply = true)
        val notice = StudioReplyNotice(draft)
        assertFalse(notice.update(true, pending))
        assertTrue(notice.update(true, StudioReplyUpdate(false, "first and last")))
        val same = StudioReplyNotice(draft)
        assertFalse(same.update(true, pending))
        assertFalse(same.update(true, StudioReplyUpdate(false, "first")))
        assertTrue(draft.copy(requestId = 2).addsReplyAfter(draft))
    }

    @Test fun onlyNearTailFollowsGrowth() {
        assertTrue(studioFollowTail(1000, 1280, 950, 64, false))
        assertTrue(studioFollowTail(0, 240, 0, 64, false))
        assertFalse(studioFollowTail(1000, 1280, 250, 64, false))
        assertFalse(studioFollowTail(1000, 1280, 985, 64, true))
    }

    @Test fun initialAndShrinkingLayoutsDoNotJump() {
        assertFalse(studioFollowTail(Int.MAX_VALUE, 850, 0, 64, false))
        assertFalse(studioFollowTail(850, Int.MAX_VALUE, 840, 64, false))
        assertFalse(studioFollowTail(850, 840, 840, 64, false))
        assertFalse(studioFollowTail(850, 850, 850, 64, false))
    }
}
