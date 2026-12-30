package dev.aah.lab

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioPublicWorkRecordTest {
    @Test fun persistsOnlyClosedVocabularyAndConfirmedOutcomes() {
        val rows = listOf(
            StudioTimelineEntry(1, "读取工程文件", StudioTimelineState.PASSED, "secret path and tool output"),
            StudioTimelineEntry(2, "provider_reasoning_or_private_tool_name", StudioTimelineState.PASSED, "secret"),
            StudioTimelineEntry(3, "构建 APK", StudioTimelineState.RUNNING),
            StudioTimelineEntry(4, "工具审批", StudioTimelineState.UNCONFIRMED, "任意不落盘的诊断文本"),
            StudioTimelineEntry(5, "安装工程 APK", StudioTimelineState.CANCELLED),
        )
        val checkpoint = StudioPublicWorkAttempt.capture(1, rows)
        assertEquals(listOf(1L, 3L, 4L, 5L), checkpoint.steps.map { it.id })
        assertEquals(StudioPublicWorkState.UNCONFIRMED, checkpoint.steps.first { it.id == 3L }.state)
        val live = StudioPublicWorkAttempt.capture(1, rows, showPending = true)
        assertEquals(StudioPublicWorkState.RUNNING, live.steps.first { it.id == 3L }.state)
        val cancelled = StudioPublicWorkAttempt.capture(1, rows, outcome = StudioPublicWorkState.CANCELLED)
        assertEquals(StudioPublicWorkState.CANCELLED, cancelled.outcome)
        assertEquals(listOf(
            StudioPublicWorkState.PASSED, StudioPublicWorkState.UNCONFIRMED,
            StudioPublicWorkState.UNCONFIRMED, StudioPublicWorkState.CANCELLED,
        ), cancelled.steps.map { it.state })

        val wire = listOf(cancelled).publicWorkJson()
        assertEquals(
            """[{"attempt":1,"outcome":"CANCELLED","steps":[{"id":1,"kind":"READ_FILE","state":"PASSED"},{"id":3,"kind":"BUILD","state":"UNCONFIRMED"},{"id":4,"kind":"APPROVAL","state":"UNCONFIRMED"},{"id":5,"kind":"INSTALL","state":"CANCELLED"}]}]""",
            wire.toString(),
        )
        assertEquals(listOf(cancelled), wire.readPublicWork())
    }

    @Test fun checkpointsIgnoreDraftsAndConflateConfirmedToolBursts() = runBlocking {
        withTimeout(5_000) {
            val firstWritten = CompletableDeferred<Unit>()
            val burstSent = CompletableDeferred<Unit>()
            val writes = mutableListOf<StudioPublicWorkAttempt>()
            val first = StudioTimelineEntry(1, "读取工程文件", StudioTimelineState.PASSED)
            val second = StudioTimelineEntry(2, "查看工程目录", StudioTimelineState.PASSED)
            val third = StudioTimelineEntry(3, "搜索工程", StudioTimelineState.PASSED)
            flow {
                emit(StudioLiveSnapshot("draft only"))
                emit(StudioLiveSnapshot(rows = listOf(first)))
                firstWritten.await()
                try {
                    emit(StudioLiveSnapshot("changed draft", rows = listOf(first.copy(detail = "different raw detail"))))
                    emit(StudioLiveSnapshot(rows = listOf(first, second)))
                    emit(StudioLiveSnapshot(rows = listOf(first, second, third)))
                } finally {
                    burstSent.complete(Unit)
                }
            }.collectPublicWorkCheckpoints(1, afterWrite = { if (writes.size == 1) burstSent.await() }) {
                writes += it
                firstWritten.complete(Unit)
            }
            assertEquals(listOf(listOf(1L), listOf(1L, 2L, 3L)), writes.map { item -> item.steps.map { it.id } })
        }
    }

    @Test fun historyBucketsAreBoundedAndSealedAttemptCannotBeRewritten() {
        val rows = (1L..30L).map { StudioTimelineEntry(it, "查询 Gradle 状态", StudioTimelineState.PASSED) }
        fun snapshot(attempt: Int) = StudioPublicWorkAttempt.capture(attempt, rows, StudioPublicWorkState.PASSED)
        val history = (1..5).map(::snapshot).fold(emptyList<StudioPublicWorkAttempt>()) { acc, next ->
            acc.retainingWorkAttempt(next)
        }
        assertEquals(listOf(3, 4, 5), history.map { it.number })
        assertEquals((7L..30L).toList(), history.last().steps.map { it.id })
        assertEquals(history, history.retainingWorkAttempt(StudioPublicWorkAttempt.capture(5, rows.take(1))))
        assertEquals(history, history.publicWorkJson().readPublicWork())
    }

    @Test fun unsafeAndMalformedLegacyDataDoesNotBecomeAnEvent() {
        val unsafe = Json.parseToJsonElement(
            """[{"attempt":"1","steps":[]},{"attempt":2,"outcome":"RUNNING","steps":[
                {"id":1,"kind":"hidden_reasoning","state":"PASSED","label":"private text"},
                {"id":2,"kind":"READ_FILE","state":"RUNNING"},
                {"id":3,"kind":"READ_FILE","state":"FAILED","detail":"private path"}
            ]},{}]"""
        )
        val read = unsafe.readPublicWork()
        assertEquals(listOf(StudioPublicWorkStep(3, StudioPublicWorkKind.READ_FILE, StudioPublicWorkState.FAILED)),
            read.single().steps)
        assertFalse(read.publicWorkJson().toString().contains("private"))
        assertTrue(Json.parseToJsonElement("""{"steps":["unexpected"]}""").readPublicWork().isEmpty())
    }

    @Test fun genericCallsAndTrustedJUnitCountsSurviveWithoutPayloadOrForgedCounts() {
        val timeline = StudioTaskTimeline()
        val generic = timeline.begin(studioToolTimelineLabel("calendar_private_tool"), StudioTimelineState.RUNNING)
        timeline.finish(generic, StudioTimelineState.PASSED, "private tool name or output", StudioJUnitCounts(30, 0))
        val test = timeline.begin(studioToolTimelineLabel("test_project"), StudioTimelineState.RUNNING)
        timeline.finish(test, StudioTimelineState.FAILED, "private failure detail", StudioJUnitCounts(5, 2))
        val saved = StudioPublicWorkAttempt.capture(1, timeline.state.value.rows)
        assertEquals(listOf(generic, test), saved.steps.map { it.id })
        assertEquals(listOf(StudioPublicWorkKind.GENERIC_TOOL, StudioPublicWorkKind.JUNIT), saved.steps.map { it.kind })
        assertEquals(listOf(null, StudioJUnitCounts(5, 2)), saved.steps.map { it.junit })
        val wire = listOf(saved).publicWorkJson()
        assertFalse(wire.toString().contains("private"))
        assertEquals(listOf(saved), wire.readPublicWork())
        val invalid = wire.toString().replace("\"failures\":2", "\"failures\":6")
        assertEquals(null, Json.parseToJsonElement(invalid).readPublicWork().single().steps.last().junit)
    }

    @Test fun replacingAModelDraftDoesNotClaimCancellation() {
        val timeline = StudioTaskTimeline()
        val progress = StudioLiveModelProgress(timeline, { it }, { true })
        progress.accept(StudioVisibleTextEvent.Started(1))
        progress.accept(StudioVisibleTextEvent.Text(1, "first private draft"))
        assertEquals("first private draft", timeline.state.value.text)

        progress.accept(StudioVisibleTextEvent.Started(2))
        progress.accept(StudioVisibleTextEvent.Text(1, "late private draft"))
        progress.accept(StudioVisibleTextEvent.Finished(1, true))
        assertEquals(null, timeline.state.value.text)
        assertEquals(StudioTimelineState.UNCONFIRMED, timeline.state.value.rows.first().state)
        assertEquals(StudioTimelineState.WAITING, timeline.state.value.rows.last().state)

        progress.accept(StudioVisibleTextEvent.Text(2, "current public reply draft"))
        assertEquals("current public reply draft", timeline.state.value.text)
        progress.accept(StudioVisibleTextEvent.Finished(2, true))
        val checkpoint = StudioPublicWorkAttempt.capture(1, timeline.state.value.rows)
        assertEquals(listOf(StudioPublicWorkState.UNCONFIRMED, StudioPublicWorkState.PASSED),
            checkpoint.steps.map { it.state })
        assertFalse(listOf(checkpoint).publicWorkJson().toString().contains("draft"))
    }

    @Test fun conversationReadsConfirmedTimelineWithoutReadingAnAssistantDraft() {
        val scope = StudioTaskScope(TaskMode.CODE, null, "https://example.test/responses", "model")
        val run = StudioRun(RunKind.MODEL, "local", ApprovalMode.REQUEST, phase = RunPhase.ACTIVE, attempt = 1)
        val running = StudioTaskRecord(scope, "user question", run = run)
        val live = StudioLiveSnapshot(text = "private draft", rows = listOf(
            StudioTimelineEntry(1, "构建 APK", StudioTimelineState.RUNNING),
        ))
        assertEquals(StudioPublicWorkState.RUNNING, running.publicWorkForConversation(live).single().steps.single().state)
        assertTrue(running.publicWorkForConversation(null).isEmpty())
        val checkpoint = StudioPublicWorkAttempt.capture(1, live.rows)
        val restored = running.copy(publicWork = listOf(checkpoint))
        assertEquals(StudioPublicWorkState.UNCONFIRMED,
            restored.publicWorkForConversation(null).single().steps.single().state)
        assertEquals(StudioPublicWorkState.RUNNING,
            restored.publicWorkForConversation(live).single().steps.single().state)
        val confirmed = StudioPublicWorkAttempt.capture(1, live.rows.map { it.copy(state = StudioTimelineState.PASSED) })
        assertEquals(StudioPublicWorkState.PASSED,
            running.copy(publicWork = listOf(confirmed)).publicWorkForConversation(live).single().steps.single().state)
        val sealed = StudioPublicWorkAttempt.capture(1, live.rows, StudioPublicWorkState.CANCELLED)
        val ended = running.copy(status = StudioTaskStatus.CANCELLED, publicWork = listOf(sealed))
        assertEquals(listOf(sealed), ended.publicWorkForConversation(live))
        assertFalse(ended.publicWorkForConversation(live).publicWorkJson().toString().contains("private draft"))
    }

    @Test fun retryWithoutAnyCurrentWorkMustNotUsePriorDeviceSuccessAsCurrentSummary() {
        val scope = StudioTaskScope(TaskMode.CODE, null, "https://example.test/responses", "model")
        val run = StudioRun(RunKind.MODEL, "local", ApprovalMode.REQUEST, phase = RunPhase.ACTIVE, attempt = 2)
        val completed = StudioPublicWorkAttempt(1, listOf(
            StudioPublicWorkStep(1, StudioPublicWorkKind.DEVICE_OPEN, StudioPublicWorkState.PASSED)
        ), StudioPublicWorkState.PASSED)
        val retry = StudioTaskRecord(scope, "Retry", run = run, publicWork = listOf(completed))
        for (live in listOf(null, StudioLiveSnapshot())) {
            val history = retry.publicWorkForConversation(live)
            assertEquals(completed, history.first())
            assertEquals(null, history.currentWorkAttempt(run.attempt))
        }
        val ordinary = StudioLiveSnapshot(rows = listOf(StudioTimelineEntry(1, "读取工程文件", StudioTimelineState.PASSED)))
        val recent = retry.publicWorkForConversation(ordinary).currentWorkAttempt(2)!!
        assertFalse(recent.steps.any { it.kind.isDeviceAction })
        val pending = StudioLiveSnapshot(rows = listOf(
            StudioTimelineEntry(2, StudioDeviceAction.CLICK.kind.title, StudioTimelineState.RUNNING)
        ))
        val live = retry.publicWorkForConversation(pending).currentWorkAttempt(2)!!
        assertEquals(StudioPublicWorkState.RUNNING, live.steps.single().state)
        val newRecord = retry.copy(publicWork = retry.publicWorkForConversation(pending).map {
            if (it.number == 2) it.copy(steps = it.steps.map { step -> step.copy(state = StudioPublicWorkState.UNCONFIRMED) })
            else it
        }.publicWorkJson().readPublicWork())
        assertEquals(StudioPublicWorkState.UNCONFIRMED,
            newRecord.publicWorkForConversation(null).currentWorkAttempt(2)!!.steps.single().state)
        assertEquals(completed, newRecord.publicWork.first())
    }
}
