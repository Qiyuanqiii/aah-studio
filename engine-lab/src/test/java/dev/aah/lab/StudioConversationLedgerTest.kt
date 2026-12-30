package dev.aah.lab

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioConversationLedgerTest {
    @get:Rule val folders = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://fixture.invalid/responses", "fixture")
    private val active = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.REQUEST, phase = RunPhase.ACTIVE, attempt = 1)

    @Test fun authenticTurnsAndLongWorkArePagedAfterColdOpenWithoutExpandingModelContext() {
        val file = File(folders.newFolder(), "studio-task.json")
        val store = StudioTaskStore(file)
        val giantReply = "a".repeat(220_000) + "end-of-exact-answer"
        fun reply(index: Int) = if (index == 1) giantReply else "assistant $index"
        var prior: StudioTaskRecord? = null
        val all = (1..4).map { index ->
            val next = nextStudioTurn(scope, "user $index", prior).copy(run = active)
            val execution = StudioTaskExecution(store, next)
            execution.start()
            val timeline = StudioTaskTimeline { row -> store.recordDisplayWork(execution.record, 1, row) }
            if (index == 3) {
                // Even a still-in-flight row may rotate out of the live preview.
                val earliest = timeline.begin("运行工程 JUnit", StudioTimelineState.RUNNING)
                for (step in 2..31) {
                    val id = timeline.begin("调用工具", StudioTimelineState.RUNNING)
                    assertTrue(timeline.finish(id, StudioTimelineState.PASSED, "private-raw-$step"))
                }
                assertTrue(timeline.state.value.rows.size <= 24)
                assertTrue(timeline.finish(earliest, StudioTimelineState.FAILED, "private-compiler-output", StudioJUnitCounts(5, 2)))
                timeline.begin("核验工程界面", StudioTimelineState.RUNNING)
            }
            val work = StudioPublicWorkAttempt.capture(1, timeline.state.value.rows, StudioPublicWorkState.PASSED)
            execution.complete(reply(index), scope, work = work)
            execution.record.also { prior = it }
        }
        val other = StudioTaskExecution(store, StudioTaskRecord(scope, "another session", run = active))
        other.start()
        other.complete("other answer", scope)

        val cold = StudioTaskStore(file)
        val session = all.first().sessionId
        assertEquals(listOf("user 3", "user 4"), cold.conversationPage(scope, session, limit = 2).turns.map { it.task })
        val first = cold.conversationPage(scope, session, excludeChangeId = all.last().changeId, limit = 2)
        assertEquals(listOf("user 2", "user 3"), first.turns.map { it.task })
        val next = cold.conversationPage(scope, session, excludeChangeId = all.last().changeId,
            before = requireNotNull(first.before), limit = 2)
        assertEquals(listOf("user 1"), next.turns.map { it.task })
        assertEquals(giantReply, next.turns.single().reply)
        assertEquals(giantReply, cold.conversationReply(scope, session, all.first().changeId))
        assertNull(cold.conversationReply(scope, other.record.sessionId, all.first().changeId))
        assertNull(next.before)
        val fromSecond = cold.conversationPage(scope, session, excludeChangeId = all[1].changeId)
        assertEquals(listOf("user 1"), fromSecond.turns.map { it.task })
        assertNull(fromSecond.before)
        val fromFirst = cold.conversationPage(scope, session, excludeChangeId = all[0].changeId)
        assertTrue(fromFirst.turns.isEmpty())
        assertNull(fromFirst.before)
        assertEquals(listOf("user 3", "user 4"),
            cold.conversationPage(scope, session, excludeChangeId = "not yet saved", limit = 2).turns.map { it.task })

        // Compare with the unmodified model-context transformation, independent of display writes.
        // Existing compaction intentionally keeps a short tail; the full visible reply stays local.
        val originalModelContext = (1..4).fold(null as StudioTaskRecord?) { record, index ->
            nextStudioTurn(scope, "user $index", record).copy(run = active).complete(reply(index), scope)
        }!!.modelHistory()
        val modelContext = requireNotNull(cold.load(scope, session)).modelHistory()
        assertEquals(originalModelContext, modelContext)
        val modelText = modelContext.toString()
        assertTrue(modelText.contains("end-of-exact-answer"))
        assertFalse(modelText.contains(giantReply))
        assertFalse(modelText.contains("GENERIC_TOOL") || modelText.contains("publicWork") || modelText.contains("private-"))
        assertEquals(listOf("another session"),
            cold.conversationPage(scope, other.record.sessionId).turns.map { it.task })
        assertTrue(cold.conversationPage(scope.copy(model = "different"), session).turns.isEmpty())

        val change = all[2].changeId
        assertTrue(first.turns.last().hasWork)
        val newest = cold.publicWorkPage(scope, session, change, limit = 12)
        val middle = cold.publicWorkPage(scope, session, change, requireNotNull(newest.before), limit = 12)
        val oldest = cold.publicWorkPage(scope, session, change, requireNotNull(middle.before), limit = 12)
        assertNull(oldest.before)
        val steps = listOf(oldest, middle, newest).flatMap { it.attempts.single().steps }
        assertEquals((1L..32L).toList(), steps.map { it.id })
        assertEquals(StudioJUnitCounts(5, 2), steps.first().junit)
        assertEquals(StudioPublicWorkState.FAILED, steps.first().state)
        assertEquals(StudioPublicWorkState.UNCONFIRMED, steps.last().state)
        assertEquals(StudioPublicWorkKind.GENERIC_TOOL, steps[1].kind)
        assertTrue(cold.publicWorkPage(scope, other.record.sessionId, change).attempts.isEmpty())
        assertTrue(cold.publicWorkPage(scope.copy(model = "different"), session, change).attempts.isEmpty())
        assertFalse(File(file.parentFile, "studio-conversation-display-v1").walkTopDown().filter { it.isFile }
            .any { it.readText().contains("private-") })
    }

    @Test fun paginatesTrulySeparateAttemptsWithoutLeakingSameNumberRowIds() {
        val store = StudioTaskStore(File(folders.newFolder(), "studio-task.json"))
        val queued = active.copy(phase = RunPhase.QUEUED, attempt = 0)
        val run = StudioTaskExecution(store, StudioTaskRecord(scope, "retry fixture", run = queued))
        run.start()
        assertTrue(run.claim())
        val first = StudioTimelineEntry(1, "构建 APK", StudioTimelineState.RUNNING)
        store.recordDisplayWork(run.record, 1, first)
        run.checkpointWithPublicWork(StudioPublicWorkAttempt.capture(1, listOf(first), StudioPublicWorkState.BLOCKED)) {
            it.copy(phase = RunPhase.PAUSED)
        }
        run.checkpoint { it.copy(phase = RunPhase.QUEUED) }
        assertTrue(run.claim())
        val second = StudioTimelineEntry(1, "读取工程文件", StudioTimelineState.PASSED)
        store.recordDisplayWork(run.record, 2, second)
        run.complete("done", scope, work = StudioPublicWorkAttempt.capture(2, listOf(second), StudioPublicWorkState.PASSED))
        val record = run.record
        val newer = store.publicWorkPage(scope, record.sessionId, record.changeId, limit = 1)
        val older = store.publicWorkPage(scope, record.sessionId, record.changeId, requireNotNull(newer.before), limit = 1)
        assertEquals(2, newer.attempts.single().number)
        assertEquals(StudioPublicWorkKind.READ_FILE, newer.attempts.single().steps.single().kind)
        assertEquals(1, older.attempts.single().number)
        assertEquals(StudioPublicWorkKind.BUILD, older.attempts.single().steps.single().kind)
        assertNull(older.before)
    }

    @Test fun migratesArchivedAuthenticRepliesAndSafeRowsWithoutCopyingLogsOrInheritedReply() {
        val oldFile = File(folders.newFolder(), "studio-task.json")
        val old = StudioTaskStore(oldFile)
        val first = StudioTaskExecution(old, StudioTaskRecord(scope, "same question", run = active))
        first.start()
        val test = StudioTimelineEntry(1, "运行工程 JUnit", StudioTimelineState.PASSED,
            "raw legacy detail", StudioJUnitCounts(3, 0))
        first.checkpoint { it.note("private legacy log") }
        first.complete("first final", scope,
            work = StudioPublicWorkAttempt.capture(1, listOf(test), StudioPublicWorkState.PASSED))
        val next = StudioTaskExecution(old, first.record.forNext("same question", scope, false).copy(run = active))
        next.start()
        next.finish(StudioTaskStatus.CANCELLED, "private old reason")

        // Emulate upgrade: copy only old production task JSON and its archive, not the new side files.
        val coldDir = folders.newFolder()
        val coldFile = oldFile.copyTo(File(coldDir, oldFile.name))
        File(oldFile.parentFile, "task-history").copyRecursively(File(coldDir, "task-history"))
        val migrated = StudioTaskStore(coldFile)
        val session = first.record.sessionId
        val turns = migrated.conversationPage(scope, session).turns
        assertEquals(listOf(first.record.changeId, next.record.changeId), turns.map { it.changeId })
        assertEquals(listOf("first final", null), turns.map { it.reply })
        assertNull(migrated.conversationReply(scope, session, next.record.changeId))
        assertEquals(StudioJUnitCounts(3, 0),
            migrated.publicWorkPage(scope, session, first.record.changeId).attempts.single().steps.single().junit)
        assertFalse(File(coldDir, "studio-conversation-display-v1").walkTopDown().filter { it.isFile }
            .any { it.readText().contains("private") || it.readText().contains("raw legacy") })
        assertNotNull(StudioTaskStore(coldFile).conversationPage(scope, session).turns.first().reply)
    }

    @Test fun displayDirectoryFailureDoesNotChangeTheAuthoritativeTaskOrReplayTheModel() {
        val parent = folders.newFolder()
        val file = File(parent, "studio-task.json")
        File(parent, "studio-conversation-display-v1").writeText("not a directory")
        var signaled = 0
        val store = StudioTaskStore(file) { signaled++ }
        val task = StudioTaskExecution(store, StudioTaskRecord(scope, "complete anyway", run = active))
        task.start()
        task.complete("the real answer", scope)
        assertTrue(signaled > 0)
        val restored = requireNotNull(StudioTaskStore(file).load(scope, task.record.sessionId))
        assertEquals(StudioTaskStatus.COMPLETED, restored.status)
        assertEquals("the real answer", restored.reply())
    }

    @Test fun coldReadReplaysAPartiallyAppliedTurnAndRebuildsADeletedHead() {
        val file = File(folders.newFolder(), "studio-task.json")
        val store = StudioTaskStore(file)
        val first = StudioTaskExecution(store, StudioTaskRecord(scope, "first", run = active))
        first.start()
        first.complete("first answer", scope)
        val second = StudioTaskExecution(store, first.record.forNext("second", scope, false).copy(run = active))
        second.start()
        second.complete("second answer", scope)
        val sessionId = first.record.sessionId
        val session = displaySession(file, sessionId)
        val newestName = studioDigest(second.record.changeId) + ".json"
        val head = File(session, "head.json")
        simulatePending(session, newestName, "head.json")
        // The row was already installed, but the process exited before replacing the head.
        head.writeText(buildJsonObject { put("changeId", first.record.changeId) }.toString())

        val cold = StudioTaskStore(file)
        assertEquals(listOf("first answer", "second answer"), cold.conversationPage(scope, sessionId).turns.map { it.reply })
        assertFalse(File(session, "pending.json").exists())
        assertTrue(head.delete())
        assertEquals(listOf(first.record.changeId, second.record.changeId),
            StudioTaskStore(file).conversationPage(scope, sessionId).turns.map { it.changeId })
        assertTrue(head.isFile)
        // Pre-journal builds could leave a valid-looking, but obsolete predecessor head.
        head.writeText(buildJsonObject { put("changeId", first.record.changeId) }.toString())
        assertEquals(listOf(first.record.changeId, second.record.changeId),
            StudioTaskStore(file).conversationPage(scope, sessionId).turns.map { it.changeId })
    }

    @Test fun coldReadRepairsAttemptIndexesAndLateFirstRowPagesExactlyOnce() {
        val file = File(folders.newFolder(), "studio-task.json")
        val store = StudioTaskStore(file)
        val run = StudioTaskExecution(store, StudioTaskRecord(scope, "restore work rows", run = active))
        run.start()
        val record = run.record
        val first = StudioTimelineEntry(1, "运行工程 JUnit", StudioTimelineState.FAILED, "not saved", StudioJUnitCounts(5, 2))
        // The first write was never installed, so row 2 has no existing link to row 1.
        for (id in 2L..32L) {
            store.recordDisplayWork(record, 1, StudioTimelineEntry(id, "调用工具", StudioTimelineState.PASSED))
        }
        val work = File(displaySession(file, record.sessionId), studioDigest(record.changeId) + ".work")
        val head = File(work, "head.json")
        val meta = File(work, "1/meta.json")
        simulatePending(work, "1/32.json", "1/meta.json", "head.json")
        assertTrue(head.delete())
        // This is an index loss, not loss of the actual structured row files.
        assertTrue(meta.delete())
        assertEquals((2L..32L).toList(), allSteps(StudioTaskStore(file), record).map { it.id })
        assertFalse(File(work, "pending.json").exists())

        // Rebuild absent indexes even without a journal. A missing actual row is not claimed.
        assertTrue(head.delete())
        assertTrue(meta.delete())
        assertFalse(File(work, "1/1.json").isFile)
        assertEquals((2L..32L).toList(), allSteps(StudioTaskStore(file), record).map { it.id })
        val resumed = StudioTaskStore(file)
        resumed.recordDisplayWork(record, 1, first)
        resumed.recordDisplayWork(record, 1, first) // repeated terminal receipt must not duplicate it
        val restored = allSteps(StudioTaskStore(file), record)
        assertEquals((1L..32L).toList(), restored.map { it.id })
        assertEquals(StudioJUnitCounts(5, 2), restored.first().junit)
        assertEquals(StudioPublicWorkState.FAILED, restored.first().state)
        val firstFile = File(work, "1/1.json")
        assertFalse(firstFile.readText().contains("not saved"))

        // Simulate a pre-journal attempt with an existing early row that no later row reaches.
        val secondFile = File(work, "1/2.json")
        secondFile.writeText(buildJsonObject {
            put("id", 2)
            put("kind", "GENERIC_TOOL")
            put("state", "PASSED")
        }.toString())
        meta.writeText(buildJsonObject { put("row", 32) }.toString())
        assertEquals((1L..32L).toList(), allSteps(StudioTaskStore(file), record).map { it.id })
    }

    @Test fun coldStoreReconcilesDurableDeviceOutcomeWhenCheckpointWasInterrupted() {
        val file = File(folders.newFolder(), "studio-task.json")
        val store = StudioTaskStore(file)
        val execution = StudioTaskExecution(store, StudioTaskRecord(scope, "cold receipt", run = active))
        execution.start()
        val timeline = StudioTaskTimeline { store.recordDisplayWork(execution.record, 1, it) }
        val id = timeline.begin(StudioDeviceAction.OPEN.kind.title, StudioTimelineState.RUNNING)
        execution.recordPublicWork(StudioPublicWorkAttempt.capture(1, timeline.state.value.rows))
        // Do not save another preview checkpoint, exactly as on a process death between writes.
        assertTrue(timeline.finish(id, StudioTimelineState.SUBMITTED))
        val cold = StudioTaskStore(file)
        val saved = requireNotNull(cold.load(scope, execution.record.sessionId))
        val preview = saved.publicWorkForConversation(null)
        val before = file.readText()
        assertEquals(StudioPublicWorkState.UNCONFIRMED, preview.single().steps.single().state)
        val page = cold.publicWorkPage(scope, saved.sessionId, saved.changeId)
        assertEquals(StudioPublicWorkState.SUBMITTED, currentDeviceReceipt(preview, 1, page, true)?.state)
        assertEquals(StudioPublicWorkState.SUBMITTED, reconcileWorkHead(page, preview.single()).single().steps.single().state)
        assertEquals(before, file.readText())
    }

    private fun allSteps(store: StudioTaskStore, record: StudioTaskRecord): List<StudioPublicWorkStep> {
        val pages = mutableListOf<StudioPublicWorkPage>()
        var before: StudioPublicWorkCursor? = null
        do {
            val page = store.publicWorkPage(scope, record.sessionId, record.changeId, before = before, limit = 7)
            check(page.before == null || page.before != before)
            pages += page
            before = page.before
        } while (before != null)
        return pages.asReversed().flatMap { page -> page.attempts.flatMap { it.steps } }
    }

    private fun displaySession(file: File, sessionId: String): File =
        File(file.parentFile, "studio-conversation-display-v1").listFiles().orEmpty()
            .map { File(it, studioDigest(sessionId)) }.single { it.isDirectory }

    private fun simulatePending(directory: File, vararg paths: String) {
        // App-private fixture filesystem only. Write the exact pending shape left by a stopped writer.
        File(directory, "pending.json").writeText(buildJsonObject {
            put("sync", false)
            put("writes", JsonArray(paths.map { path -> buildJsonObject {
                put("path", path)
                put("value", Json.parseToJsonElement(File(directory, path).readText()))
            } }))
        }.toString())
    }

    @Test fun interruptedCreatedProjectMoveReplaysOnlyAfterMatchingPrimaryCompletion() {
        val file = File(folders.newFolder(), "studio-task.json")
        val store = StudioTaskStore(file)
        val origin = scope.copy(mode = TaskMode.NEW_PROJECT, target = "content://fixture/workspace")
        val destination = scope.copy(mode = TaskMode.PROJECT, target = "content://fixture/created")
        val run = StudioTaskExecution(store, StudioTaskRecord(origin, "create fixture", run = active))
        run.start()
        val record = run.record
        for (id in 1L..32L)
            store.recordDisplayWork(record, 1, StudioTimelineEntry(id, "准备工程目录", StudioTimelineState.PASSED))

        val reply = "a".repeat(220_000) + "end of the complete display reply"
        val ledger = StudioConversationLedger(File(file.parentFile, "studio-conversation-display-v1"))
        ledger.stageScopeMove(record, destination, reply)
        // Killing the process before the primary task write must not publish the staged answer.
        assertNull(StudioTaskStore(file).conversationReply(destination, record.sessionId, record.changeId))
        assertTrue(StudioTaskStore(file).publicWorkPage(destination, record.sessionId, record.changeId).attempts.isEmpty())
        assertEquals(32, StudioTaskStore(file).publicWorkPage(origin, record.sessionId, record.changeId, limit = 64)
            .attempts.single().steps.size)

        // Write only the authoritative JSON, as if interrupted before the directory rename.
        val serial = Json.parseToJsonElement(file.readText()).jsonObject
        val prior = (serial["sessions"] as JsonArray).single().jsonObject
        fun authoritative(target: String) {
            val changed = JsonObject(prior + mapOf(
                "mode" to JsonPrimitive("PROJECT"), "target" to JsonPrimitive(target),
                "status" to JsonPrimitive("COMPLETED"),
            ))
            file.writeText(JsonObject(serial + ("sessions" to JsonArray(listOf(changed)))).toString())
        }
        authoritative("content://fixture/different")
        assertNull(StudioTaskStore(file).conversationReply(destination, record.sessionId, record.changeId))
        authoritative(requireNotNull(destination.target))

        val cold = StudioTaskStore(file)
        assertEquals(reply, cold.conversationReply(destination, record.sessionId, record.changeId))
        assertEquals((1L..32L).toList(), cold.publicWorkPage(destination, record.sessionId, record.changeId, limit = 64)
            .attempts.single().steps.map { it.id })
        assertTrue(cold.publicWorkPage(origin, record.sessionId, record.changeId).attempts.isEmpty())
        assertNull(cold.conversationReply(origin, record.sessionId, record.changeId))
        assertNull(cold.conversationReply(destination, record.sessionId, "other change"))
        assertNull(cold.conversationReply(destination, "other session", record.changeId))
        // Completed replay is idempotent and drops the redundant staged copy.
        assertEquals(reply, StudioTaskStore(file).conversationReply(destination, record.sessionId, record.changeId))
        val finished = requireNotNull(ledger.scopeMove(record.sessionId))
        assertTrue(finished.finished)
        assertNull(finished.reply)
    }

    @Test fun projectCreationMovesOnlyTheAuthorizedConversationPartition() {
        val store = StudioTaskStore(File(folders.newFolder(), "studio-task.json"))
        val oldScope = scope.copy(mode = TaskMode.NEW_PROJECT, target = "content://fixture/workspace")
        val newScope = scope.copy(mode = TaskMode.PROJECT, target = "content://fixture/project")
        val run = StudioTaskExecution(store, StudioTaskRecord(oldScope, "create fixture", run = active))
        run.start()
        store.recordDisplayWork(run.record, 1, StudioTimelineEntry(1, "准备工程目录", StudioTimelineState.PASSED))
        run.complete("created", newScope)
        val final = run.record
        assertTrue(store.conversationPage(oldScope, final.sessionId).turns.isEmpty())
        assertEquals("created", store.conversationPage(newScope, final.sessionId).turns.single().reply)
        assertEquals(StudioPublicWorkKind.PREPARE_PROJECT,
            store.publicWorkPage(newScope, final.sessionId, final.changeId).attempts.single().steps.single().kind)
    }
}
