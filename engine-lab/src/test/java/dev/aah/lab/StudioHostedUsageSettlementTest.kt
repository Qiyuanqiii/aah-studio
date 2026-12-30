package dev.aah.lab

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioHostedUsageSettlementTest {
    @get:Rule val temp = TemporaryFolder()
    private val file get() = File(temp.root, "sessions")
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://api.deepseek.com/v1/responses", "fixture")
    private val run = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.AUTO)
    private val rows = MutableStateFlow<List<StudioTaskRecord>>(emptyList())
    private val report = ResponsesUsage(109, 100, 6)
    private val kind = ModelRequestKind.WEB_SEARCH

    private fun store() = StudioTaskStore(file)
    private fun task(draft: StudioTaskRecord = StudioTaskRecord(scope, "first", run = run)): StudioTaskExecution {
        val disk = store()
        return StudioTaskExecution(disk, disk.start(draft)) { item ->
            rows.value = listOf(item) + rows.value.filterNot { it.changeId == item.changeId }
        }.apply { assertTrue(claim()) }
    }
    private fun load(task: StudioTaskExecution) = requireNotNull(store().load(scope, task.record.sessionId))
    private fun reserve(task: StudioTaskExecution) = requireNotNull(rows.reserveHostedSearch(task, task.record.run!!.attempt))

    private enum class Boundary { NORMAL, BEFORE_RESPONSE, AFTER_PARSE }

    @Test fun ordinarySuccessPersistsOneReport() = exercise(Boundary.NORMAL)
    @Test fun queueCancelBeforeResponseHasOneReservationButNoUsage() = exercise(Boundary.BEFORE_RESPONSE)
    @Test fun queueCancelAfterParseSettlesTheCancelledTaskWithoutRevivingIt() = exercise(Boundary.AFTER_PARSE)

    private fun exercise(boundary: Boundary) = runTest {
        val task = task()
        val record = task.record
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val idle = CountDownLatch(1)
        val posts = AtomicInteger()
        fun gate() {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.method == "POST" && request.url.toString() == "https://api.deepseek.com/anthropic/v1/messages")
            posts.incrementAndGet()
            if (boundary == Boundary.BEFORE_RESPONSE) gate()
            val json = """{"stop_reason":"end_turn","content":[{"type":"server_tool_use","id":"s","name":"web_search"},
                {"type":"web_search_tool_result","tool_use_id":"s","content":[]}],"usage":{"input_tokens":90,
                "cache_creation_input_tokens":4,"cache_read_input_tokens":6,"output_tokens":9}}"""
            val source = object : ForwardingSource(Buffer().writeUtf8(json)) {
                override fun close() {
                    if (boundary == Boundary.AFTER_PARSE) gate() // response.use closes after studioJsonObject returns
                    super.close()
                }
            }.buffer()
            val body = object : ResponseBody() {
                override fun contentType(): MediaType? = null
                override fun contentLength() = json.length.toLong()
                override fun source() = source
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture").body(body).build()
        }.build()
        http.dispatcher.idleCallback = Runnable { idle.countDown() }
        val tool = StudioExtensionTools(StudioExtensionSettings(StudioWebMode.HOSTED),
            ProviderSettings("https://api.deepseek.com/v1", "fixture", "fixture-key"), null, webHttp = http,
            reserveHosted = { rows.reserveHostedSearch(task, record.run!!.attempt) }).tools().single { it.name == "web_search" }
        val call = async(start = CoroutineStart.UNDISPATCHED) { tool.execute(buildJsonObject { put("query", "fixture") }) }
        var terminal: StudioTaskRecord? = null
        try {
            if (boundary != Boundary.NORMAL) {
                assertTrue("transport gate", entered.await(10, TimeUnit.SECONDS))
                val work = StudioPublicWorkAttempt(record.run!!.attempt, emptyList(), StudioPublicWorkState.CANCELLED)
                task.cancelFromQueue(work) {
                    terminal = load(task)
                    assertEquals(StudioTaskStatus.CANCELLED, terminal!!.status)
                    assertEquals(0L, terminal!!.run!!.tokens)
                    call.cancel()
                }
                task.checkpoint { error("a general checkpoint must not run after cancellation") }
            }
        } finally {
            release.countDown()
        }
        try {
            call.join()
            assertTrue("settlement callback returned", idle.await(10, TimeUnit.SECONDS))
            assertEquals(boundary != Boundary.NORMAL, call.isCancelled)
            assertEquals(1, posts.get())
            val saved = load(task)
            val r = requireNotNull(saved.run)
            val reported = boundary != Boundary.BEFORE_RESPONSE
            assertEquals(1, r.requests)
            assertEquals(if (reported) 109L else 0L, r.tokens)
            val cache = if (reported) InputCache(100, 6, 1) else null
            assertEquals(cache, r.inputCache)
            assertEquals(StudioRequestMetrics(1, cache), r.requestMetrics[kind])
            assertEquals(saved, task.record)
            assertEquals(saved, rows.value.single())
            terminal?.let {
                val expectedRun = if (reported) it.run!!.withResponseUsage(report, kind) else it.run
                assertEquals(it.copy(run = expectedRun), saved) // timestamp, outcome, receipts and public work are sealed
            }
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test fun twoConcurrentReservationsAreIndependentAndAReceiptIsOneShot() {
        val task = task()
        val first = reserve(task)
        val second = reserve(task)
        task.cancelFromQueue(null) {}
        val pool = Executors.newFixedThreadPool(4)
        try {
            listOf(first, second, second, first).map { settle -> pool.submit { settle(report) } }.forEach { it.get() }
        } finally { pool.shutdownNow() }
        val saved = load(task)
        assertEquals(StudioTaskStatus.CANCELLED, saved.status)
        assertEquals(2, saved.run!!.requests)
        assertEquals(218L, saved.run.tokens)
        assertEquals(StudioRequestMetrics(2, InputCache(200, 12, 2)), saved.run.requestMetrics[kind])
        assertNull(rows.reserveHostedSearch(task, saved.run.attempt))
    }

    @Test fun oldReceiptCannotChargeAResumedAttemptOrItsQueuedCancellation() {
        for (claimAgain in listOf(false, true)) {
            val task = task()
            val receipt = reserve(task)
            val oldAttempt = task.record.run!!.attempt
            task.checkpoint { it.copy(phase = RunPhase.PAUSED) }
            task.checkpoint { it.resumeAfterConfirmation(strict = true, extra = false) }
            if (claimAgain) {
                assertTrue(task.claim())
                assertNull(rows.reserveHostedSearch(task, oldAttempt))
            } else task.cancelFromQueue(null) {} // Attempt number has not incremented, but queue admission has.
            val newer = load(task)
            receipt(report)
            assertEquals(newer, load(task))
            assertEquals(newer, task.record)
        }
    }

    @Test fun aSupersededTurnSettlesOnlyItsExistingCancelledArchive() {
        val old = task()
        val receipt = reserve(old)
        old.cancelFromQueue(null) {}
        val ended = load(old)
        val next = task(ended.forNext("second", scope, newConversation = false).copy(run = run))
        val newer = load(next)
        receipt(report)
        assertEquals(newer, load(next))
        val expected = ended.copy(run = ended.run!!.withResponseUsage(report, kind))
        assertEquals(expected, store().tasks().single { it.changeId == ended.changeId })
        assertEquals(listOf(newer, expected), rows.value) // no reorder, no resurrection
    }

    @Test fun deletedOwnerIsNotRecreatedByAnInFlightReceipt() {
        val task = task()
        val receipt = reserve(task)
        task.cancelFromQueue(null) {}
        assertTrue(file.delete())
        rows.value = emptyList()
        receipt(report)
        assertNull(store().load())
        assertFalse(file.exists())
        assertTrue(rows.value.isEmpty())
    }

    @Test fun nonCancelledTerminalRecordsNeverAcceptLateUsage() {
        for (status in listOf(StudioTaskStatus.COMPLETED, StudioTaskStatus.FAILED, StudioTaskStatus.INTERRUPTED)) {
            val task = task()
            val receipt = reserve(task)
            task.finish(status, "sealed")
            val sealed = load(task)
            receipt(report)
            assertEquals(sealed, load(task))
            assertEquals(sealed, task.record)
        }
    }

    @Test fun settlementMergesIntoTheNewestCheckpointWithoutRewritingIt() {
        val task = task()
        val receipt = reserve(task)
        val cur = load(task)
        val advanced = store().save(cur.copy(run = cur.run!!.copy(step = "new step").withFacts("checked" to "new"),
            endNote = "other checkpoint"))
        receipt(report)
        val expected = advanced.copy(run = advanced.run!!.withResponseUsage(report, kind))
        assertEquals(expected, load(task))
        assertEquals(expected, task.record)
    }

    @Test fun missingArchiveDoesNotRecreateTheOldTurnOrMoveTheNewOne() {
        val old = task()
        val receipt = reserve(old)
        old.cancelFromQueue(null) {}
        val ended = load(old)
        val next = task(ended.forNext("second", scope, false).copy(run = run))
        val newer = load(next)
        val archive = File(temp.root, "task-history/${studioDigest(ended.changeId)}.json")
        assertTrue(archive.delete())
        val hot = file.readBytes()
        val shown = rows.value
        receipt(report)
        assertFalse(archive.exists())
        assertArrayEquals(hot, file.readBytes())
        assertEquals(newer, load(next))
        assertEquals(shown, rows.value)
    }

    @Test fun settlementWriteFailureCannotBeReplayedOrReclassified() {
        val task = task()
        val receipt = reserve(task)
        task.cancelFromQueue(null) {}
        val sealed = load(task)
        // The atomically staged file cannot replace this directory. Fail without changing the owner.
        val blocked = File(temp.root, "sessions.new")
        assertTrue(blocked.mkdir())
        val marker = File(blocked, "fixture").apply { writeText("block replacement") }
        assertThrows(java.io.IOException::class.java) { receipt(report) }
        assertEquals(sealed, load(task))
        assertTrue(marker.delete())
        assertTrue(blocked.delete())
        receipt(report)
        assertEquals(sealed, load(task))
    }
}
