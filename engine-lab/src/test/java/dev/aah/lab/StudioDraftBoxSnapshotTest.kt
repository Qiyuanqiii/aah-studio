package dev.aah.lab

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StudioDraftBoxSnapshotTest {
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://example.test/v1", "demo")
    private val namespace = scope.draftNamespace()
    private fun key(id: String?) = draftKey(namespace, id)
    private fun row(id: String, at: Long = 1L) = StudioTaskSummary(id, id, StudioTaskStatus.COMPLETED, at)
    private fun record(id: String) = StudioTaskRecord(scope, id, sessionId = id)
    private val bad = """{"text":"","quote":"bad flag","fromUser":0}"""
    private fun readonly(saved: Map<String, String>) =
        StudioDrafts(saved::get, saved::containsKey) { _, _ -> error("Listing must not write") }

    @Test fun countAndIndicatorsUseExactlyTheRowsThatCanBeOpened() = runBlocking {
        val saved = mapOf(
            key(null) to bad,
            key("recent") to StudioDraft("recent text").encode(),
            key("recent-bad") to """{"text":[]}""",
            key("cold-bad") to bad,
            key("cold-text") to StudioDraft("cold text").encode(),
            key("cold-quote") to StudioDraft(quote = StudioMessage("cold quote", false)).encode(),
        )
        val rows = listOf(row("recent"), row("recent-bad"))
        val records = listOf("cold-bad", "cold-text", "cold-quote", "cold-text").map(::record)
        for (newDraft in listOf(bad, StudioDraft("new text").encode())) {
            val box = readonly(saved + (key(null) to newDraft)).loadDraftBox(scope, rows, records) {
                row(it, if (it == "cold-quote") 3L else 2L)
            }
            val expected = listOf<String?>("recent", "cold-quote", "cold-text")
            val ids = if (newDraft == bad) expected else listOf(null) + expected
            assertNull(box.readFailure)
            assertEquals(ids, box.entries.map { it.sessionId })
            assertEquals(ids.size, box.count)
            for (id in listOf(null, "recent", "recent-bad", "cold-bad", "cold-text", "cold-quote", "missing")) {
                assertEquals("marker for $id", id in ids, box.hasDraft(id))
            }
        }
    }

    @Test fun onlyMalformedOrEmptySlotsAreNotDraftsAndAreNotDeleted() = runBlocking {
        val saved = mapOf(key(null) to bad, key("bad") to """{"text":"x","quote":"y","fromUser":{}}""",
            key("empty") to StudioDraft().encode())
        val box = readonly(saved).loadDraftBox(scope, listOf(row("bad"), row("empty")), emptyList()) {
            error("No archive lookup expected")
        }
        assertNull(box.readFailure)
        assertTrue(box.entries.isEmpty())
        assertEquals(0, box.count)
        assertFalse(box.hasDraft(null))
        assertFalse(box.hasDraft("bad"))
    }

    @Test fun archiveReadFailureKeepsRecentAndNewAndRetryRestoresTheArchive() = runBlocking {
        val saved = listOf(null, "recent", "cold").associate { key(it) to StudioDraft(it ?: "new").encode() }
        val failure = IOException("synthetic archive unavailable")
        val drafts = readonly(saved)
        val recent = listOf(row("recent"))
        val records = listOf(record("cold"))
        val partial = drafts.loadDraftBox(scope, recent, records) { throw failure }
        assertSame(failure, partial.readFailure)
        assertEquals(listOf(null, "recent"), partial.entries.map { it.sessionId })
        assertEquals(2, partial.count)
        val recovered = drafts.loadDraftBox(scope, recent, records) { row(it) }
        assertNull(recovered.readFailure)
        assertEquals(listOf(null, "recent", "cold"), recovered.entries.map { it.sessionId })
        assertEquals(3, recovered.count)
    }

    @Test fun recentStorageFailureIsReportedWithoutDroppingReadableRows() = runBlocking {
        val failure = IOException("synthetic unreadable row")
        val saved = listOf(null, "bad-io", "recent").associate { key(it) to StudioDraft(it ?: "new").encode() }
        val drafts = StudioDrafts({ id -> if (id == key("bad-io")) throw failure else saved[id] },
            saved::containsKey) { _, _ -> error("Listing must not write") }
        val box = drafts.loadDraftBox(scope, listOf(row("bad-io"), row("recent")), emptyList()) { row(it) }
        assertSame(failure, box.readFailure)
        assertEquals(listOf(null, "recent"), box.entries.map { it.sessionId })
        assertEquals(2, box.count)
        assertFalse(box.hasDraft("bad-io"))
    }

    @Test fun readingThePublishedCountOrRowMarkersDoesNotTouchStorage() = runBlocking {
        val saved = mapOf(key("r") to StudioDraft("known").encode())
        var lookups = 0
        val drafts = StudioDrafts({ lookups++; saved[it] }, { lookups++; saved.containsKey(it) }) {
            _, _ -> error("Listing must not write")
        }
        val box = drafts.loadDraftBox(scope, listOf(row("r")), emptyList()) { row(it) }
        val before = lookups
        repeat(100) {
            assertEquals(1, box.count)
            assertTrue(box.hasDraft("r"))
            assertFalse(box.hasDraft(null))
        }
        assertEquals(before, lookups)
    }

    @Test fun clearAndUndoInvalidateAnOldReadButFlushAloneDoesNot() = runBlocking {
        val saved = mutableMapOf(key("cold") to StudioDraft("unsent").encode())
        val drafts = StudioDrafts(saved::get, saved::containsKey) { key, raw ->
            if (raw == null) saved.remove(key) else saved[key] = raw
        }
        val records = listOf(record("cold"))
        val started = drafts.revision
        val old = drafts.loadDraftBox(scope, emptyList(), records) { row(it) }
        val original = drafts[key("cold")]
        drafts[key("cold")] = StudioDraft()
        assertNotEquals(started, drafts.revision)
        assertEquals(0, old.without(key("cold")).count)
        assertEquals(0, drafts.loadDraftBox(scope, emptyList(), records) { row(it) }.count)
        val cleared = drafts.revision
        assertTrue(drafts.restoreIfEmpty(key("cold"), original))
        assertNotEquals(cleared, drafts.revision)
        val undone = drafts.revision
        drafts.flush()
        assertEquals(undone, drafts.revision)
        val restored = drafts.loadDraftBox(scope, emptyList(), records) { row(it) }
        assertEquals("unsent", restored.entries.single().text)
        assertTrue(restored.hasDraft("cold"))
    }

    @Test(expected = CancellationException::class) fun cancelledStorageReadDoesNotPublishAPartialSnapshot() = runBlocking {
        val drafts = StudioDrafts({ throw CancellationException("cancelled fixture") }, { true }) { _, _ -> }
        drafts.loadDraftBox(scope, emptyList(), emptyList()) { row(it) }
        Unit
    }

    @Test fun oneUnreadableColdRowNeverHidesItsNeighboursAndRetryRestoresIt() = runBlocking {
        val ids = listOf("a", "b", "c")
        val saved = (listOf(null, "recent") + ids).associate { key(it) to StudioDraft(it ?: "new").encode() }
        for (badId in ids) for (operation in listOf("exists", "read", "resolve")) {
            for (failure in listOf(IOException("unavailable"), ClassCastException("wrong preference type"))) {
                var broken = true
                fun check(op: String, id: String) {
                    if (broken && operation == op && id == key(badId)) throw failure
                }
                val drafts = StudioDrafts({ check("read", it); saved[it] }, { check("exists", it); it in saved }) {
                    _, _ -> error("Listing must not write")
                }
                suspend fun load() = drafts.loadDraftBox(scope, listOf(row("recent")), ids.map(::record)) {
                    check("resolve", key(it)); row(it)
                }
                val partial = load()
                assertEquals("$badId/$operation", listOf(null, "recent") + (ids - badId), partial.entries.map { it.sessionId })
                assertSame(failure, partial.readFailure)
                assertEquals(4, partial.count)
                assertFalse(partial.hasDraft(badId))
                broken = false
                val complete = load()
                assertNull(complete.readFailure)
                assertEquals(listOf(null, "recent") + ids, complete.entries.map { it.sessionId })
            }
        }
    }

    @Test fun keepTheFirstReadFailureAndStillPropagateCancellationFromALaterColdRow() = runBlocking {
        val saved = listOf(null, "recent", "a", "b", "c").associate { key(it) to StudioDraft(it ?: "new").encode() }
        val first = IOException("first unavailable row")
        var second: Exception = IOException("second unavailable row")
        val drafts = readonly(saved)
        suspend fun load() = drafts.loadDraftBox(scope, listOf(row("recent")), listOf("a", "b", "c").map(::record)) {
            when (it) { "a" -> throw first; "b" -> throw second; else -> row(it) }
        }
        val partial = load()
        assertSame(first, partial.readFailure)
        assertEquals(listOf(null, "recent", "c"), partial.entries.map { it.sessionId })
        second = CancellationException("cancelled after partial results")
        try {
            load()
            fail("Cancellation must not publish partial results")
        } catch (cancelled: CancellationException) {
            assertSame(second, cancelled)
        }
    }

    @Test fun failureEnumeratingTheArchiveAsAWholeKeepsNewAndRecent() = runBlocking {
        val saved = listOf(null, "recent").associate { key(it) to StudioDraft(it ?: "new").encode() }
        val failure = IOException("archive enumeration unavailable")
        val unavailable = object : AbstractList<StudioTaskRecord>() {
            override val size get() = 1
            override fun get(index: Int): StudioTaskRecord = throw failure
        }
        val partial = readonly(saved).loadDraftBox(scope, listOf(row("recent")), unavailable) {
            error("No archive record was read")
        }
        assertSame(failure, partial.readFailure)
        assertEquals(listOf(null, "recent"), partial.entries.map { it.sessionId })
    }

    @Test fun mixedPreferencesOnlyPublishGenuineStringDraftsAndNeverRewriteThem() = runBlocking {
        val saved = mapOf(
            key(null) to """{"text":null}""", key("recent") to """{"text":42}""",
            key("bad-quote") to """{"text":"","quote":null,"fromUser":false}""",
            key("bad-array") to """{"text":[]}""", key("text") to """{"text":"42"}""",
            key("quote") to """{"text":"","quote":"null","fromUser":false}""",
        )
        val records = listOf("bad-quote", "bad-array", "text", "quote").map(::record)
        val box = readonly(saved).loadDraftBox(scope, listOf(row("recent")), records) { row(it) }
        assertEquals(listOf("text", "quote"), box.entries.map { it.sessionId })
        assertEquals(2, box.count)
        assertEquals("42", box.entries.first().text)
        assertEquals("null", box.entries.last().quote?.text)
        assertNull(box.readFailure)
    }
}
