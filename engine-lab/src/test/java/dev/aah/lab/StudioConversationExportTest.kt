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

    @Test fun exportsAllPagesOldestFirstWithoutSwitchingSessions() = runBlocking {
        var row = store.save(StudioTaskRecord(scope, "问题 01").complete("答复 01", scope))
        for (i in 2..19) {
            val n = i.toString().padStart(2, '0')
            row = store.save(row.forNext("问题 $n", scope, false).complete("答复 $n", scope))
        }
        val summary = store.updateConversation(scope, row.sessionId, title = "周报 🚀").single()
        val other = store.save(StudioTaskRecord(scope, "另一段对话").complete("保密", scope))
        val plan = store.conversationExport(scope, summary)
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
