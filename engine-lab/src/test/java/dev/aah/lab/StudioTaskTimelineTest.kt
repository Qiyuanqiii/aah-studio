package dev.aah.lab

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioTaskTimelineTest {
    @Test
    fun onlyAnExplicitActiveRequestCanUpdateText() {
        val timeline = StudioTaskTimeline()
        assertFalse(timeline.visibleText(1, "not started"))
        assertTrue(timeline.beginRequest(1))
        assertTrue(timeline.visibleText(1, "第一行\n第二行"))
        assertFalse(timeline.beginRequest(1))
        assertFalse(timeline.visibleText(2, "not started either"))
        assertEquals("第一行\n第二行", timeline.state.value.text)

        assertTrue(timeline.finishRequest(1, accepted = true))
        assertFalse(timeline.visibleText(1, "too late"))
        assertEquals("第一行\n第二行", timeline.state.value.text)

        assertTrue(timeline.beginRequest(2))
        assertNull(timeline.state.value.text)
        assertFalse(timeline.finishRequest(1, accepted = false))
        assertFalse(timeline.visibleText(1, "out of order"))
        assertTrue(timeline.visibleText(2, "partial"))
        assertTrue(timeline.finishRequest(2, accepted = false))
        assertNull(timeline.state.value.text)
    }

    @Test
    fun aCoalescedReplacementStillCarriesItsOwnRequestIdentity() {
        val timeline = StudioTaskTimeline()
        timeline.beginRequest(17)
        timeline.visibleText(17, "前一请求的未完成内容")
        val first = timeline.state.value
        timeline.finishRequest(17, accepted = false)
        timeline.beginRequest(18)
        timeline.visibleText(18, "下一请求的第一批正文")
        val next = timeline.state.value

        // A conflated UI collector may only receive first and next, not the intervening null.
        assertEquals(17L, first.requestId)
        assertEquals(18L, next.requestId)
        assertNotEquals(first.requestId, next.requestId)
        assertEquals("下一请求的第一批正文", next.text)
        timeline.close(StudioTimelineState.CANCELLED)
        assertNull(timeline.state.value.requestId)
    }

    @Test
    fun narrowingSealsThatRoundUntilAReissuedRequestStarts() {
        val timeline = StudioTaskTimeline()
        timeline.beginRequest(10)
        timeline.visibleText(10, "old scope")
        timeline.invalidateText()

        assertNull(timeline.state.value.text)
        assertFalse(timeline.beginRequest(10))
        assertFalse(timeline.visibleText(10, "late old scope"))
        assertFalse(timeline.finishRequest(10, accepted = true))
        assertTrue(timeline.beginRequest(11))
        assertTrue(timeline.visibleText(11, "new scope"))
        assertEquals("new scope", timeline.state.value.text)
    }

    @Test
    fun sameToolNameRemainsTwoCallsAndOnlyRealStartChangesWaiting() {
        val timeline = StudioTaskTimeline()
        val first = timeline.begin("运行测试", StudioTimelineState.WAITING)
        val second = timeline.begin("运行测试", StudioTimelineState.WAITING)
        assertNotEquals(first, second)
        assertFalse(timeline.finish(first, StudioTimelineState.RUNNING))
        assertTrue(timeline.start(first))
        assertFalse(timeline.start(first))
        assertEquals(listOf(StudioTimelineState.RUNNING, StudioTimelineState.WAITING),
            timeline.state.value.rows.map { it.state })
        assertTrue(timeline.finish(first, StudioTimelineState.FAILED, "有断言失败"))
        assertTrue(timeline.finish(second, StudioTimelineState.CANCELLED, "用户未批准"))
        assertFalse(timeline.finish(first, StudioTimelineState.PASSED))
        assertFalse(timeline.start(second))
        assertEquals("有断言失败", timeline.state.value.rows[0].detail)
        assertEquals("用户未批准", timeline.state.value.rows[1].detail)
    }

    @Test
    fun aCompletedTurnCannotPromoteUnfinishedTestsOrAcceptLateCallbacks() {
        val timeline = StudioTaskTimeline()
        val result = timeline.begin("读取工程", StudioTimelineState.RUNNING)
        val tests = timeline.begin("运行测试", StudioTimelineState.RUNNING)
        val approval = timeline.begin("等待审批", StudioTimelineState.WAITING)
        timeline.finish(result, StudioTimelineState.PASSED)
        timeline.beginRequest(24)
        timeline.visibleText(24, "临时草稿")

        timeline.close(StudioTimelineState.PASSED)
        val snapshot = timeline.state.value
        assertNull(snapshot.text)
        assertEquals(listOf(StudioTimelineState.PASSED, StudioTimelineState.UNCONFIRMED, StudioTimelineState.UNCONFIRMED),
            snapshot.rows.map { it.state })
        assertFalse(timeline.finish(tests, StudioTimelineState.PASSED))
        assertFalse(timeline.start(approval))
        assertFalse(timeline.visibleText(24, "late"))
        assertFalse(timeline.beginRequest(25))
        assertEquals(0L, timeline.begin("new", StudioTimelineState.RUNNING))
        timeline.close(StudioTimelineState.FAILED)
        assertEquals(snapshot, timeline.state.value)
    }

    @Test
    fun afterSwitchingAnOldAttemptCannotAffectAnotherWithSameProviderId() {
        val old = StudioTaskTimeline()
        val current = StudioTaskTimeline()
        assertEquals(StudioLiveSnapshot(), current.state.value)
        old.beginRequest(1)
        val oldApproval = old.begin("旧审批", StudioTimelineState.WAITING)
        val newApproval = current.begin("新审批", StudioTimelineState.WAITING)
        current.beginRequest(1)
        current.visibleText(1, "新回合")
        old.close(StudioTimelineState.CANCELLED)

        assertFalse(old.start(oldApproval))
        assertFalse(old.visibleText(1, "旧会话的正文"))
        assertEquals(newApproval, current.state.value.rows.single().id)
        assertEquals(StudioTimelineState.WAITING, current.state.value.rows.single().state)
        assertEquals("新回合", current.state.value.text)
    }

    @Test
    fun receiptsAndVisibleTextAreBoundedAndPreviouslyPublishedRowsStayImmutable() {
        val timeline = StudioTaskTimeline()
        val active = timeline.begin("等待审批", StudioTimelineState.WAITING)
        val initial = timeline.state.value
        val longLabel = "阶段\n" + "名".repeat(200)
        val longDetail = "真实\r\n" + "回".repeat(300)

        repeat(50) {
            val id = timeline.begin(longLabel, StudioTimelineState.RUNNING)
            assertTrue(timeline.finish(id, StudioTimelineState.PASSED, longDetail))
        }
        val rows = timeline.state.value.rows
        assertEquals(24, rows.size)
        assertEquals(active, rows.first().id)
        assertEquals(100, rows.last().label.length)
        assertEquals(180, rows.last().detail!!.length)
        assertFalse(rows.last().label.contains('\n'))
        assertFalse(rows.last().detail!!.contains('\r'))
        assertEquals(1, initial.rows.size)
        assertThrows(UnsupportedOperationException::class.java) { (rows as MutableList).clear() }

        timeline.beginRequest(1)
        timeline.visibleText(1, "a".repeat(23_999) + "😌" + "tail")
        assertEquals(23_999, timeline.state.value.text!!.length)
        assertEquals('a', timeline.state.value.text!!.last())
    }

    @Test
    fun concurrentStableAndStaleUpdatesNeverResurrectAClosedAttempt() {
        val timeline = StudioTaskTimeline()
        timeline.beginRequest(1)
        val workers = Executors.newFixedThreadPool(8)
        try {
            val start = CountDownLatch(1)
            val oldCalls = List(7) { worker ->
                workers.submit<List<Long>> {
                    check(start.await(5, TimeUnit.SECONDS))
                    List(40) { call ->
                        timeline.visibleText(1, "old-$worker-$call")
                        val id = timeline.begin("tool", StudioTimelineState.RUNNING)
                        timeline.finish(id, StudioTimelineState.FAILED)
                        id
                    }
                }
            }
            val stop = workers.submit {
                check(start.await(5, TimeUnit.SECONDS))
                timeline.close(StudioTimelineState.CANCELLED)
            }
            start.countDown()
            stop.get(5, TimeUnit.SECONDS)
            val started = oldCalls.flatMap { it.get(5, TimeUnit.SECONDS) }.filter { it > 0 }
            assertEquals(started.distinct().size, started.size)
            assertFalse(timeline.beginRequest(2))
            assertNull(timeline.state.value.text)
            assertTrue(timeline.state.value.rows.size <= 24)
            assertTrue(timeline.state.value.rows.all {
                it.state == StudioTimelineState.FAILED || it.state == StudioTimelineState.UNCONFIRMED
            })
        } finally {
            workers.shutdownNow()
        }
    }
}
