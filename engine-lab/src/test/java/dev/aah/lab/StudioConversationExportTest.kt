package dev.aah.lab

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioConversationExportTest {
    @get:Rule val root = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://fixture.invalid/responses", "fixture")
    private val store by lazy { StudioTaskStore(root.root.resolve("task.json")) }

    private suspend fun StudioConversationExport.render(format: StudioExportFormat) =
        StringBuilder().also { writeTo(it, format) }.toString()

    private fun turnFile(changeId: String) = root.root.resolve("studio-conversation-display-v1")
        .walkTopDown().single { it.name == "${studioDigest(changeId)}.json" }

    @Test fun exportsAllPagesOldestFirstWithoutSwitchingSessions() = runBlocking {
        var row = store.save(StudioTaskRecord(scope, "问题 01").complete("答复 01", scope))
        for (i in 2..19) {
            val n = i.toString().padStart(2, '0')
            row = store.save(row.forNext("问题 $n", scope, false).complete("答复 $n", scope))
        }
        val summary = store.updateConversation(scope, row.sessionId, title = "周报 🚀").single()
        val other = store.save(StudioTaskRecord(scope, "另一段对话").complete("保密", scope))
        val plan = store.conversationExport(scope, summary)
        assertEquals(plan.revision, StudioTaskStore(root.root.resolve("task.json")).conversationExport(scope, summary).revision)
        assertEquals(19, plan.turns)
        assertEquals(0, plan.missingReplies)
        val md = plan.render(StudioExportFormat.MARKDOWN)
        assertTrue(md.startsWith("# 周报 🚀\n"))
        val expected = (1..19).flatMap { n ->
            val id = n.toString().padStart(2, '0')
            listOf("问题 $id", "答复 $id")
        }
        assertEquals(expected, md.lines().filter { it.startsWith("问题") || it.startsWith("答复") })
        assertFalse(md.contains("保密"))
        assertEquals(other, store.load())
    }

    @Test fun previewIsPinnedToItsHeadEvenIfAnotherTurnArrives() = runBlocking {
        val first = store.save(StudioTaskRecord(scope, "检查代码").complete("原文\n~~~kt\nval x = 1\n~~~", scope))
        val export = store.conversationExport(scope, store.recent(scope).single())
        store.save(first.forNext("新消息", scope, false).complete("新回复", scope))
        val text = export.render(StudioExportFormat.TEXT)
        assertTrue(text.startsWith("检查代码\n\n[1] 我\n"))
        assertTrue(text.contains("原文\n~~~kt\nval x = 1\n~~~"))
        assertFalse(text.contains("新回复"))
    }

    @Test fun renamingWhileChoosingADestinationRequiresNewConfirmationButPinningDoesNot() = runBlocking {
        val saved = store.save(StudioTaskRecord(scope, "原问题").complete("答复", scope))
        val session = store.recent(scope).single().copy(updatedAtMillis = 0L)
        val preview = store.conversationExport(scope, session)
        val original = preview.render(StudioExportFormat.MARKDOWN)
        val other = StudioTaskStore(root.root.resolve("task.json"))

        other.updateConversation(scope, session.sessionId, pinned = true)
        assertEquals(preview.revision, store.conversationExport(scope, session).revision)

        val renamed = other.updateConversation(scope, session.sessionId, title = "新标题").single()
        val refreshed = store.conversationExport(scope, session)
        assertEquals(preview.head, refreshed.head)
        assertNotEquals(preview.revision, refreshed.revision)
        assertEquals("新标题", refreshed.title)
        assertEquals(saved.updatedAtMillis, refreshed.updatedAtMillis)
        assertEquals("# 新标题\n" + original.substringAfter('\n'), refreshed.render(StudioExportFormat.MARKDOWN))
        assertEquals(original, preview.render(StudioExportFormat.MARKDOWN))

        other.updateConversation(scope, session.sessionId, title = session.originalTitle)
        assertEquals(preview.revision, store.conversationExport(scope, renamed).revision)
    }

    @Test fun previewTimeAloneDoesNotChangeTheExportRevision() {
        val pages = listOf(StudioExportPage("id", "same content"))
        fun revision(time: Long) = StudioConversationExport(
            title = "标题", turns = 1, missingReplies = 0, pages = pages, updatedAtMillis = time,
        ) { error("The revision uses the captured pages") }.revision
        assertEquals(revision(1L), revision(2L))
    }

    @Test fun readsFullDisplayReplyAndRedactsCredentials() = runBlocking {
        val run = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.REQUEST, phase = RunPhase.ACTIVE, attempt = 1)
        val execution = StudioTaskExecution(store, StudioTaskRecord(scope, "密钥 sk-private123", run = run))
        execution.start()
        val reply = "示".repeat(125_000) + "\nBearer private456\n最后一行"
        execution.complete(reply, scope)
        val plan = store.conversationExport(scope, store.recent(scope).single())
        val text = plan.render(StudioExportFormat.MARKDOWN)
        assertEquals(125_000, text.count { it == '示' })
        assertTrue(text.endsWith("最后一行\n"))
        assertFalse(text.contains("private123") || text.contains("private456"))
    }

    @Test fun unfinishedTurnHasStatusInsteadOfFabricatedAnswer() = runBlocking {
        store.save(StudioTaskRecord(scope, "仍在处理"))
        val plan = store.conversationExport(scope, store.recent(scope).single())
        assertEquals(1, plan.missingReplies)
        assertTrue(plan.render(StudioExportFormat.TEXT).contains("回复尚未完成"))
    }

    @Test fun completingTheSameTurnRequiresNewConfirmation() {
        val run = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.REQUEST, phase = RunPhase.ACTIVE, attempt = 1)
        val execution = StudioTaskExecution(store, StudioTaskRecord(scope, "问题", run = run))
        execution.start()
        val session = store.recent(scope).single()
        val preview = runBlocking { store.conversationExport(scope, session) }
        assertEquals(1, preview.missingReplies)
        execution.complete("选择位置期间完成的回复", scope)

        val output = StringBuilder()
        assertThrows(IllegalStateException::class.java) {
            runBlocking { preview.writeTo(output, StudioExportFormat.TEXT) }
        }
        assertFalse(output.contains("选择位置期间完成的回复"))
        val updated = runBlocking { store.conversationExport(scope, session) }
        assertEquals(preview.head, updated.head)
        assertNotEquals(preview.revision, updated.revision)
        assertEquals(0, updated.missingReplies)
        assertTrue(runBlocking { updated.render(StudioExportFormat.TEXT) }.contains("选择位置期间完成的回复"))
    }

    @Test fun missingLinkedTurnIsNotTheEndOfHistory() {
        val first = store.save(StudioTaskRecord(scope, "一").complete("答一", scope))
        val middle = store.save(first.forNext("二", scope, false).complete("答二", scope))
        store.save(middle.forNext("三", scope, false).complete("答三", scope))
        val session = store.recent(scope).single()
        val preview = runBlocking { store.conversationExport(scope, session) }
        assertEquals(3, preview.turns)
        check(turnFile(middle.changeId).delete())

        val readable = store.conversationPage(scope, session.sessionId)
        assertEquals(listOf("三"), readable.turns.map { it.task })
        assertTrue(readable.incomplete)
        assertNull(readable.before)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { store.conversationExport(scope, session) }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { preview.render(StudioExportFormat.MARKDOWN) }
        }
        val selected = root.newFile().apply { writeText("existing document") }
        var opens = 0
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                writeVerifiedConversation(root.newFolder(), { preview.writeTo(it, StudioExportFormat.MARKDOWN) }) {
                    opens++
                    selected.outputStream()
                }
            }
        }
        assertEquals("existing document", selected.readText())
        assertEquals(0, opens)
    }

    @Test fun cycleAtAnExactPageBoundaryCannotLookLikeACompleteConversation() {
        val first = store.save(StudioTaskRecord(scope, "1").complete("答1", scope))
        var last = first
        for (n in 2..8) last = store.save(last.forNext("$n", scope, false).complete("答$n", scope))
        val session = store.recent(scope).single()
        assertEquals(8, runBlocking { store.conversationExport(scope, session) }.turns)
        val file = turnFile(first.changeId)
        file.writeText(file.readText().replaceFirst("{", """{"previous":"${last.changeId}","""))

        assertThrows(IllegalStateException::class.java) {
            runBlocking { store.conversationExport(scope, session) }
        }
    }

    @Test fun refusesForeignScope() {
        store.save(StudioTaskRecord(scope, "原文").complete("回复", scope))
        val summary = store.recent(scope).single()
        assertThrows(IllegalStateException::class.java) {
            runBlocking { store.conversationExport(scope.copy(model = "other"), summary) }
        }
    }

    @Test fun safeFilenameHasCorrectExtensionAndNoSplitSurrogate() {
        assertEquals("项目_评审.md", conversationFileName("../项目:评审", StudioExportFormat.MARKDOWN))
        assertEquals("AAH 对话.txt", conversationFileName("/../", StudioExportFormat.TEXT))
        val long = "a".repeat(63)
        assertEquals("$long.txt", conversationFileName(long + "🚀", StudioExportFormat.TEXT))
        assertFalse(conversationFileName("sk-private", StudioExportFormat.TEXT).contains("private"))
    }
}
