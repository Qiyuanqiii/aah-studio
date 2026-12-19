package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioNavigationTest {
    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://project/one", "https://example.test/responses", "model")
    private val run = StudioRun(RunKind.MODEL, "One", ApprovalMode.REQUEST)
    private val completed = StudioTaskRecord(scope, "first", run = run).complete("answer", scope)

    @Test fun onlyTheVisibleConversationCanContributeContext() {
        val next = nextStudioTurn(scope, "second", completed)
        assertEquals(completed.sessionId, next.sessionId)
        assertEquals(completed.history, next.history)
        assertEquals(completed.changeId, next.previousChangeId)
        val blank = nextStudioTurn(scope, "new", null)
        assertTrue(blank.history.isEmpty())
        assertNull(blank.previousChangeId)
        assertNotEquals(completed.sessionId, blank.sessionId)
    }

    @Test fun switchingTargetOrProviderNeverResumesAnUnrelatedConversation() {
        for (other in listOf(scope.copy(target = "content://project/two"), scope.copy(model = "other"),
                scope.copy(endpoint = "https://elsewhere.test/responses"), scope.copy(mode = TaskMode.CODE, target = null))) {
            val next = nextStudioTurn(other, "second", completed)
            assertTrue(next.history.isEmpty())
            assertNotEquals(completed.sessionId, next.sessionId)
        }
        val newProject = scope.copy(mode = TaskMode.NEW_PROJECT)
        assertTrue(nextStudioTurn(newProject, "new", completed.copy(scope = newProject)).history.isEmpty())
    }

    @Test fun localAndUnfinishedTasksDoNotBecomeModelHistory() {
        for (kind in listOf(RunKind.BUILD, RunKind.TEST)) {
            val local = completed.copy(run = run.copy(kind = kind))
            local.checkConversationProvider(null)
            assertTrue(nextStudioTurn(scope, "new", local).history.isEmpty())
        }
        val unfinished = completed.copy(status = StudioTaskStatus.RUNNING)
        assertNotEquals(completed.sessionId, nextStudioTurn(scope, "new", unfinished).sessionId)
    }

    @Test fun verifyBothEndpointAndModelBeforeOpeningAnotherProject() {
        completed.checkConversationProvider(ProviderSettings("https://example.test/", "model", "fixture"))
        for (other in listOf(null, ProviderSettings("https://example.test", "different", "fixture"),
                ProviderSettings("https://other.test", "model", "fixture"))) {
            assertThrows(IllegalStateException::class.java) { completed.checkConversationProvider(other) }
        }
    }

    @Test fun localBuildSummaryUsesRealTestCountsAndTheFinalOutcome() {
        val report = "Tests run: 2, Failures: 0\n已归档\n已构建 APK"
        assertEquals("2 项测试通过，已生成调试 APK。", localBuildReply(report, true))
        assertEquals("", localBuildReply(report, false))
        assertEquals("3 项测试中有 1 项失败。", localBuildReply("Tests run: 3, Failures: 1", false))
        assertEquals("已生成调试 APK。", localBuildReply("无测试文件", true))
    }

    @Test fun bothArtifactWordingsCountAsABuiltApkAndTheReplyFollowsTheSigner() {
        val debug = "Tests run: 2, Failures: 0\n已生成调试 APK · dev.aah.sample · 1024 字节"
        val signed = "Tests run: 2, Failures: 0\n签名身份 · 自有密钥 · 证书 SHA-256 abcd\n" +
            "已生成签名 APK · dev.aah.sample · 1024 字节"
        assertTrue(generatedApkOutput(debug))
        assertTrue(generatedApkOutput(signed))
        assertFalse(generatedApkOutput("Tests run: 2, Failures: 0\n已构建 APK"))
        assertEquals("2 项测试通过，已生成调试 APK。", localBuildReply(debug, generatedApkOutput(debug)))
        assertEquals("2 项测试通过，已生成签名 APK。", localBuildReply(signed, generatedApkOutput(signed)))
        assertEquals("已生成签名 APK。", localBuildReply("无测试文件\n已生成签名 APK · dev.aah.sample · 1024 字节", true))
    }

    @Test fun failedLocalTestShowsTheSpecificCaseOnceAndKeepsTheFullDiagnosticInTheLog() {
        val failure = "JUnit 4.13.2 (isolated Android process)\nTests run: 1, Failures: 1\n" +
            "increasesTheCount(dev.aah.sample.counter.CounterTest): expected true"
        val log = "第 1 次执行\n$failure\n"
        val failed = completed.copy(status = StudioTaskStatus.FAILED, endNote = failure,
            run = run.copy(kind = RunKind.BUILD, log = log + failure + "\n"))
        assertEquals("1 项测试失败。\nCounterTest.increasesTheCount", failed.displayTaskNote(""))
        assertEquals(log, failed.displayTaskLog())
        assertEquals(log + failure + "\n", failed.run!!.log)
        val retry = log + "第 2 次执行\n$failure\n"
        val repeated = failed.copy(run = run.copy(kind = RunKind.TEST, log = retry))
        assertEquals(retry, repeated.displayTaskLog())
        assertEquals(failure, failed.copy(run = run).displayTaskNote(""))
        assertEquals(failure, failed.copy(run = run.copy(log = log)).displayTaskNote(""))
        assertEquals("资源编译失败", failed.copy(endNote = "资源编译失败").displayTaskNote(""))
        assertEquals("安装已取消", failed.copy(status = StudioTaskStatus.CANCELLED, endNote = "安装已取消").displayTaskNote(""))
    }

    private val junitFailure = "JUnit 4.13.2 (isolated Android process)\nTests run: 1, Failures: 1\n" +
        "increasesTheCount(dev.aah.sample.counter.CounterTest):"

    private fun queuedFailure(kind: RunKind, report: String): StudioTaskRecord {
        val reason = report.take(400)
        val original = if (kind == RunKind.TEST) "compile_test · $report" else report
        val state = run.copy(kind = kind, attempt = 1, reason = reason)
            .note("第 1 次执行").note(original).note(reason)
        return completed.copy(status = StudioTaskStatus.FAILED, endNote = reason.take(280), run = state)
    }

    @Test fun compileTestKeepsTheToolPrefixWithoutRepeatingTheQueueReport() {
        val failed = queuedFailure(RunKind.TEST, junitFailure)
        assertEquals("第 1 次执行\ncompile_test · $junitFailure\n", failed.displayTaskLog())
    }

    @Test fun longLocalFailuresKeepTheCompleteReportWithoutShorterCopies() {
        for (length in listOf(362, 512)) {
            val report = "$junitFailure expected true, got false".padEnd(length, 'x')
            for (kind in listOf(RunKind.BUILD, RunKind.TEST)) {
                val failed = queuedFailure(kind, report)
                val prefix = if (kind == RunKind.TEST) "compile_test · " else ""
                val original = "第 1 次执行\n$prefix$report\n"
                assertEquals("1 项测试失败。\nCounterTest.increasesTheCount", failed.displayTaskNote(""))
                assertEquals("$kind, $length characters", original, failed.displayTaskLog())
                assertEquals(original + report.take(400) + "\n", failed.run!!.log)
            }
        }
    }

    @Test fun successfulRetryKeepsOneCompleteReportFromTheFailedAttempt() {
        val report = "$junitFailure expected true".padEnd(512, 'x')
        val retry = queuedFailure(RunKind.BUILD, report).retryRecord()
        val next = requireNotNull(retry.run).copy(attempt = 2, reason = "已构建 APK")
            .note("第 2 次执行").note("Tests run: 1, Failures: 0")
        val success = retry.copy(run = next).complete("已构建 APK", retry.scope)
        assertEquals("第 1 次执行\n$report\n手动重试 · 保留上次执行回执\n第 2 次执行\n" +
            "Tests run: 1, Failures: 0\n已构建 APK", success.displayTaskLog().trimEnd())
    }

    @Test fun separateAttemptsDifferentErrorsAndModelReportsAreNotMerged() {
        val first = "$junitFailure expected true"
        val second = "$junitFailure expected false"
        val log = "第 1 次执行\n$first\n第 2 次执行\n$first\n$second\n"
        val failed = completed.copy(status = StudioTaskStatus.FAILED, endNote = second,
            run = run.copy(kind = RunKind.BUILD, attempt = 2, reason = second, log = log))
        assertEquals(log, failed.displayTaskLog())
        val model = queuedFailure(RunKind.MODEL, first)
        assertEquals("第 1 次执行\n$first\n$first\n", model.displayTaskLog())
    }

    @Test fun buildFailureSummaryKeepsUnrecognizedErrorsAndDoesNotReusePriorTestCounts() {
        val first = "JUnit 4.13.2 (isolated Android process)\nTests run: 3, Failures: 2\n" +
            "first(p.SomeTest): missing\nsecond(p.OtherTest):"
        val record = completed.copy(status = StudioTaskStatus.FAILED, endNote = first,
            run = run.copy(kind = RunKind.BUILD, log = "$first\n"))
        assertEquals("3 项测试中有 2 项失败。\nSomeTest.first", record.displayTaskNote(""))
        val malformed = first.substringBefore("first(") + "unexpected test runner error"
        assertEquals(malformed, record.copy(endNote = malformed).displayTaskNote(""))
        assertEquals("已生成调试 APK。", localBuildReply("$first\n第 2 次执行\n已构建 APK", true))
        assertEquals("2 项测试通过，已生成调试 APK。", localBuildReply("$first\n第 2 次执行\nTests run: 2, Failures: 0", true))
    }
}
