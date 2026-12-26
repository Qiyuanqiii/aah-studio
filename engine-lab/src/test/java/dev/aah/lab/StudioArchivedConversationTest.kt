package dev.aah.lab

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioArchivedConversationTest {
    @get:Rule val files = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://project/one", "", "local")
    private val run = StudioRun(RunKind.MODEL, "local", ApprovalMode.REQUEST)

    private fun reply(store: StudioTaskStore, draft: StudioTaskRecord, value: String) =
        StudioTaskExecution(store, store.start(draft.copy(run = run))).apply {
            assertTrue(claim())
            complete(value, scope)
        }.record

    @Test fun openingTheOldInspectorAfterEvictionContinuesFromTheCorrection() {
        for (newer in 23..25) {
            val file = File(files.newFolder("after-$newer"), "tasks.json")
            val store = StudioTaskStore(file)
            val red = reply(store, StudioTaskRecord(scope, "paint red"), "red")
            val blue = reply(store, nextStudioTurn(scope, "actually blue", red), "blue")
            repeat(newer) { store.start(StudioTaskRecord(scope, "unrelated $it", run = run)) }

            val reopened = StudioTaskStore(file)
            val items = StudioQueueRestore(reopened.tasks()).merge(emptyList())
            val inspector = items.single { it.changeId == red.changeId }
            assertTrue(items.any { it.changeId == blue.changeId })
            val opened = reopened.conversationFromTask(inspector.scope, inspector.sessionId)
            assertEquals(blue, opened)
            assertNull(reopened.conversationFromTask(scope.copy(target = "content://project/two"), inspector.sessionId))
            assertNull(reopened.conversationFromTask(scope.copy(model = "other"), inspector.sessionId))
            val next = reopened.start(nextStudioTurn(scope, "continue", opened).copy(run = run))
            assertEquals(blue.sessionId, next.sessionId)
            assertEquals(blue.history, next.modelHistory())
            assertEquals("blue", next.reply())
            assertEquals(listOf("red", "blue"), reopened.conversationPage(scope, next.sessionId,
                excludeChangeId = next.changeId).turns.map { it.reply })
        }
    }

    @Test fun missingOrLaggingDisplayIndexCannotOverrideAnAuthoritativeArchivedHead() {
        val file = File(files.newFolder(), "tasks.json")
        val store = StudioTaskStore(file)
        val red = reply(store, StudioTaskRecord(scope, "red please"), "red")
        val ledger = file.resolveSibling("studio-conversation-display-v1")
        val snapshot = files.newFolder()
        assertTrue(ledger.copyRecursively(snapshot))
        val blue = reply(store, nextStudioTurn(scope, "blue instead", red), "blue")
        repeat(24) { store.start(StudioTaskRecord(scope, "unrelated $it", run = run)) }
        assertEquals(blue, StudioTaskStore(file).conversationFromTask(scope, red.sessionId))

        // Simulate an unavailable display write (the actual task archive still has both turns).
        assertTrue(ledger.renameTo(file.resolveSibling("complete-ledger")))
        val reopened = StudioTaskStore(file)
        assertEquals(blue, reopened.conversationFromTask(scope, red.sessionId))
        assertTrue(snapshot.copyRecursively(ledger))
        assertEquals(blue, reopened.conversationFromTask(scope, red.sessionId))
        // A pre-index archive can still prove this small, complete chain from its original transcripts.
        assertTrue(file.resolveSibling("task-history").resolve("heads").renameTo(file.resolveSibling("saved-heads")))
        assertEquals(blue, reopened.conversationFromTask(scope, red.sessionId))
        assertEquals(setOf(red.changeId, blue.changeId),
            reopened.tasks().filter { it.sessionId == red.sessionId }.map { it.changeId }.toSet())
    }

    @Test fun ambiguousLegacyTerminalTurnsStayInspectableButCannotStartAStaleContinuation() {
        val file = File(files.newFolder(), "tasks.json")
        val store = StudioTaskStore(file)
        val first = reply(store, StudioTaskRecord(scope, "paint red"), "red")
        val second = StudioTaskExecution(store, store.start(nextStudioTurn(scope, "try blue", first).copy(run = run)))
        assertTrue(second.claim())
        second.finish(StudioTaskStatus.CANCELLED)
        repeat(24) { store.start(StudioTaskRecord(scope, "other $it", run = run)) }
        val reopened = StudioTaskStore(file)
        assertEquals(second.record, reopened.conversationFromTask(scope, first.sessionId))
        val heads = file.resolveSibling("task-history").resolve("heads")
        assertTrue(heads.renameTo(file.resolveSibling("saved-heads")))
        assertNull(reopened.conversationFromTask(scope, first.sessionId))
        assertEquals(setOf(first.changeId, second.record.changeId),
            reopened.tasks().filter { it.sessionId == first.sessionId }.map { it.changeId }.toSet())
    }


    @Test fun aStaleOpenInspectorCannotForkANewerAlreadyEvictedTurn() {
        val file = File(files.newFolder(), "tasks.json")
        val store = StudioTaskStore(file)
        val red = reply(store, StudioTaskRecord(scope, "paint red"), "red")
        val staleDraft = nextStudioTurn(scope, "from old tab", red).copy(run = run)
        val blue = reply(store, nextStudioTurn(scope, "blue instead", red), "blue")
        repeat(24) { store.start(StudioTaskRecord(scope, "other $it", run = run)) }
        val reopened = StudioTaskStore(file)
        assertThrows(IllegalStateException::class.java) { reopened.start(staleDraft) }
        assertEquals(blue, reopened.conversationFromTask(scope, red.sessionId))
        assertTrue(reopened.tasks().none { it.changeId == staleDraft.changeId })
    }

    @Test fun anIndexWriteFailureKeepsTheOldOwnerAndTheNewTurnCanBeSubmittedOnce() {
        val file = File(files.newFolder(), "tasks.json")
        val store = StudioTaskStore(file)
        val old = reply(store, StudioTaskRecord(scope, "hello"), "hello")
        repeat(23) { store.start(StudioTaskRecord(scope, "other $it", run = run)) }
        val archive = file.resolveSibling("task-history")
        assertTrue(archive.mkdir())
        val blocked = archive.resolve("heads")
        blocked.writeText("unavailable")
        val next = StudioTaskRecord(scope, "next", run = run)
        assertThrows(IllegalStateException::class.java) { store.start(next) }
        val reopened = StudioTaskStore(file)
        assertEquals(old, reopened.load(scope, old.sessionId))
        assertTrue(reopened.tasks().none { it.changeId == next.changeId })
        assertTrue(blocked.renameTo(file.resolveSibling("held")))
        reopened.start(next)
        assertNull(reopened.load(scope, old.sessionId))
        assertEquals(old, reopened.conversationFromTask(scope, old.sessionId))
        assertEquals(1, reopened.tasks().count { it.changeId == next.changeId })
    }

    @Test fun firstSubmissionCanCarryPreparedContextWithoutScanningOtherArchives() {
        val file = File(files.newFolder(), "tasks.json")
        val store = StudioTaskStore(file)
        val other = reply(store, StudioTaskRecord(scope, "unrelated archived task"), "unrelated")
        repeat(24) { store.start(StudioTaskRecord(scope, "other $it", run = run)) }
        assertNull(store.load(scope, other.sessionId))
        // Record a bad unrelated legacy file. Preparing a fresh thread does not resolve any
        // of its turns by scanning task-history; the display migration already completed.
        File(file.resolveSibling("task-history"), "unrelated.json").writeText("{")
        val prepared = StudioTaskRecord(scope, "read guide").complete("guide", scope)
        val draft = nextStudioTurn(scope, "apply guide", prepared).copy(run = run)
        val saved = StudioTaskStore(file).start(draft)
        assertEquals(prepared.sessionId, saved.sessionId)
        assertEquals("guide", saved.reply())
        assertEquals(prepared.history, saved.modelHistory())
    }

    @Test fun aColdKnownSessionWithoutAReadableHeadDoesNotBecomeANewConversation() {
        val file = File(files.newFolder(), "tasks.json")
        val store = StudioTaskStore(file)
        val old = reply(store, StudioTaskRecord(scope, "old turn"), "old")
        repeat(24) { store.start(StudioTaskRecord(scope, "other $it", run = run)) }
        val archive = file.resolveSibling("task-history")
        val parent = File(archive, "${studioDigest(old.changeId)}.json")
        assertTrue(parent.renameTo(file.resolveSibling("missing-parent")))
        val draft = nextStudioTurn(scope, "continue", old).copy(run = run)
        val reopened = StudioTaskStore(file)
        assertThrows(IllegalStateException::class.java) { reopened.start(draft) }
        val head = File(archive.resolve("heads"), studioDigest(old.sessionId))
        assertTrue(head.renameTo(file.resolveSibling("missing-head")))
        // The same-session display file is evidence of prior storage, not a model history source.
        assertThrows(IllegalStateException::class.java) { reopened.start(draft) }
        assertNull(reopened.load(scope, old.sessionId))
    }

    @Test fun legacyIndexSkipsUnrelatedCorruptionWithoutHoldingTheStoreLockOrRescanningOnSubmit() {
        val file = File(files.newFolder(), "tasks.json")
        val store = StudioTaskStore(file)
        val old = reply(store, StudioTaskRecord(scope, "old"), "red")
        val newest = reply(store, nextStudioTurn(scope, "correction", old), "blue")
        repeat(24) { store.start(StudioTaskRecord(scope, "other $it", run = run)) }
        val archive = file.resolveSibling("task-history")
        assertTrue(archive.resolve("heads").renameTo(file.resolveSibling("old-heads")))
        val template = archive.resolve("${studioDigest(old.changeId)}.json").readText()
        repeat(1000) { index ->
            val id = "unrelated-$index"
            archive.resolve("${studioDigest(id)}.json").writeText(
                template.replace(old.changeId, id).replace(old.sessionId, "session-$index"))
        }
        archive.resolve("damaged.json").writeText("{")

        val reached = CountDownLatch(1)
        val resume = CountDownLatch(1)
        var failures = 0
        val cold = StudioTaskStore(file) {
            failures++
            reached.countDown()
            resume.await(10, TimeUnit.SECONDS)
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val scan = pool.submit<List<StudioTaskRecord>> { cold.tasks() }
            assertTrue(reached.await(10, TimeUnit.SECONDS))
            val submitted = pool.submit<StudioTaskRecord> {
                cold.start(StudioTaskRecord(scope, "during recovery", run = run))
            }
            val admitted = submitted.get(5, TimeUnit.SECONDS)
            assertEquals("during recovery", admitted.task)
            resume.countDown()
            val records = scan.get(10, TimeUnit.SECONDS)
            assertEquals(1000, records.count { it.changeId.startsWith("unrelated-") })
            assertEquals(newest, cold.conversationFromTask(scope, old.sessionId))
            val next = cold.start(nextStudioTurn(scope, "continue", newest).copy(run = run))
            assertEquals("blue", next.reply())
            assertEquals(1, failures)
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun cachedLegacyParentIsRecheckedAtSubmissionAndUnreadableLatestCannotBeReplaced() {
        val file = File(files.newFolder(), "tasks.json")
        val store = StudioTaskStore(file)
        val old = reply(store, StudioTaskRecord(scope, "old"), "red")
        val latest = reply(store, nextStudioTurn(scope, "correction", old), "blue")
        repeat(24) { store.start(StudioTaskRecord(scope, "other $it", run = run)) }
        val archive = file.resolveSibling("task-history")
        assertTrue(archive.resolve("heads").renameTo(file.resolveSibling("old-heads")))
        val cold = StudioTaskStore(file)
        assertEquals(latest, cold.conversationFromTask(scope, old.sessionId))
        val entry = archive.resolve("${studioDigest(latest.changeId)}.json")
        assertTrue(entry.renameTo(file.resolveSibling("missing-latest")))
        val draft = nextStudioTurn(scope, "continue", latest).copy(run = run)
        assertThrows(IllegalStateException::class.java) { cold.start(draft) }
        assertNull(cold.conversationFromTask(scope, old.sessionId))
        assertNull(StudioTaskStore(file).conversationFromTask(scope, old.sessionId))
        assertNull(store.load(scope, old.sessionId))
    }

    @Test fun damagedSameSessionCannotAuthorizeAnOlderTurnEvenWithoutDisplayMetadata() {
        val file = File(files.newFolder(), "tasks.json")
        val store = StudioTaskStore(file)
        val old = reply(store, StudioTaskRecord(scope, "old"), "red")
        val latest = reply(store, nextStudioTurn(scope, "correction", old), "blue")
        repeat(24) { store.start(StudioTaskRecord(scope, "other $it", run = run)) }
        val archive = file.resolveSibling("task-history")
        val ledger = file.resolveSibling("studio-conversation-display-v1")
        assertTrue(ledger.renameTo(file.resolveSibling("old-ledger")))
        val cold = StudioTaskStore(file)
        assertEquals(latest, cold.conversationFromTask(scope, old.sessionId))
        val entry = archive.resolve("${studioDigest(latest.changeId)}.json")
        entry.writeText(entry.readText().replace("COMPLETED", "DAMAGED"))
        assertNull(cold.conversationFromTask(scope, old.sessionId))
        assertThrows(IllegalStateException::class.java) {
            cold.start(nextStudioTurn(scope, "continue", latest).copy(run = run))
        }

        assertTrue(archive.resolve("heads").renameTo(file.resolveSibling("old-heads")))
        val legacy = StudioTaskStore(file)
        assertNull(legacy.conversationFromTask(scope, old.sessionId))
        assertThrows(IllegalStateException::class.java) {
            legacy.start(nextStudioTurn(scope, "start stale", old).copy(run = run))
        }
        assertNull(store.load(scope, old.sessionId))
    }

    @Test fun submissionBeforeFirstDisplayMigrationDoesNotScanAndBothTurnsAreImported() {
        val file = File(files.newFolder(), "tasks.json")
        val store = StudioTaskStore(file)
        val old = reply(store, StudioTaskRecord(scope, "old"), "old answer")
        repeat(24) { store.start(StudioTaskRecord(scope, "other $it", run = run)) }
        val ledger = file.resolveSibling("studio-conversation-display-v1")
        assertTrue(ledger.renameTo(file.resolveSibling("old-ledger")))
        file.resolveSibling("task-history").resolve("damaged.json").writeText("{")
        var failures = 0
        val cold = StudioTaskStore(file) { failures++ }
        val next = cold.start(nextStudioTurn(scope, "continue", old).copy(run = run))
        assertEquals(0, failures)
        assertFalse(ledger.exists())
        cold.tasks()
        assertEquals(1, failures)
        val turns = cold.conversationPage(scope, old.sessionId).turns
        assertEquals(listOf(old.changeId, next.changeId), turns.map { it.changeId })
        assertEquals(listOf("old answer", null), turns.map { it.reply })
    }

}
