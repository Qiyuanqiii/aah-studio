package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class StudioTimelineReceiptTest {
    @Test
    fun completedBuiltInTestsRequireSuccessfulHostResultAndNonzeroCount() {
        val receipt = """{"status":"passed","tests_run":3,"failures":0,"diagnostics":"local diagnostics"}"""
        assertEquals(StudioTimelineState.PASSED to "JUnit · 3 项测试通过",
            studioToolTimelineOutcome("test_project", result(true, receipt)))
        assertEquals(StudioTimelineState.PASSED to "JUnit · 3 项测试通过", studioProjectTestTimelineOutcome(receipt))
        assertEquals(StudioTimelineState.UNCONFIRMED to "未确认有实际执行且通过的 JUnit 测试",
            studioToolTimelineOutcome("test_project", result(false, receipt)))

        for (body in listOf(
            """{"status":"passed","tests_run":0,"failures":0}""",
            """{"status":"passed","tests_run":"2","failures":0}""",
            """{"status":"passed","tests_run":2,"failures":1}""",
            """{"status":"failed","tests_run":2,"failures":0}""",
            """{"status":"failed","tests_run":2,"failures":3}""",
            """{"status":"no_tests","tests_run":1,"failures":0}""",
            "全部测试都通过了",
        )) {
            assertEquals(StudioTimelineState.UNCONFIRMED to "未确认有实际执行且通过的 JUnit 测试",
                studioToolTimelineOutcome("test_project", result(true, body)))
        }
    }

    @Test
    fun failureAndNoTestsDoNotExposeCompilerDiagnosticsOrClaimSuccess() {
        val failed = """{"status":"failed","tests_run":5,"failures":2,"diagnostics":"local test log"}"""
        val empty = """{"status":"no_tests","tests_run":0,"failures":0}"""
        assertEquals(StudioTimelineState.FAILED to "JUnit · 5 项测试 · 2 项失败",
            studioToolTimelineOutcome("test_project", result(false, failed)))
        assertEquals(StudioTimelineState.UNCONFIRMED to "没有实际执行的 JUnit 测试",
            studioToolTimelineOutcome("test_project", result(false, empty)))
    }

    @Test
    fun uiVerificationRequiresHostAssertionsRatherThanASnapshotOrSuccessEnvelope() {
        val verified = """{"status":"VERIFIED","initial":"Count 0","steps":[
            {"status":"VERIFIED","clicked":"Increment","observed":"Count 1"}],
            "observed":"Count 1","visual":"private visual marker"}"""
        val initialOnly = """{"status":"VERIFIED","initial":"Count 0","steps":[],"observed":"Count 0"}"""
        val stepsOnly = """{"status":"VERIFIED","steps":[
            {"status":"VERIFIED","clicked":"Increment","observed":"Count 1"}],"observed":"Count 1"}"""
        for (body in listOf(verified, initialOnly, stepsOnly)) {
            assertEquals(StudioTimelineState.PASSED to null,
                studioToolTimelineOutcome("verify_project_ui", result(true, body)))
        }
        val snapshot = """{"snapshot":"private snapshot token","observations":[{"text":"Count 0"}]}"""
        val negatives = listOf(snapshot, "VERIFIED",
            """{"status":"VERIFIED","steps":[],"observed":"Count 0"}""",
            """{"status":"VERIFIED","initial":0,"steps":[],"observed":"Count 0"}""",
            """{"status":"VERIFIED","initial":"Count 0","steps":[],"observed":"Count 1"}""",
            verified.replace("Increment", ""),
            verified.replaceFirst("Count 1", "different step result"),
            verified.replace("clicked", "untrusted_argument"),
            verified.replace("\"status\":\"VERIFIED\",\"clicked\"", "\"status\":\"CLICK_SUBMITTED\",\"clicked\""))
        for (body in negatives) {
            assertEquals(StudioTimelineState.UNCONFIRMED to null,
                studioToolTimelineOutcome("verify_project_ui", result(true, body)))
        }
        assertEquals(StudioTimelineState.UNCONFIRMED to null,
            studioToolTimelineOutcome("verify_project_ui", result(false, verified)))
    }

    @Test
    fun workerSubmissionAndStatusQueryNeverBecomeTestResults() {
        assertEquals("提交 Gradle 作业", studioToolTimelineLabel("gradle_start_job"))
        val submitted = """{"state":"submitted","job_id":"sample job"}"""
        val queried = """{"state":"succeeded","tests":6,"failures":0,"errors":0,"skipped":0}"""
        assertEquals(StudioTimelineState.PASSED to "已提交，等待构建器结果",
            studioToolTimelineOutcome("gradle_start_job", result(true, submitted)))
        assertEquals(StudioTimelineState.PASSED to "状态查询已完成",
            studioToolTimelineOutcome("gradle_job_status", result(true, queried)))
        assertEquals(StudioTimelineState.FAILED to null, studioToolTimelineOutcome("gradle_start_job", result(false, submitted)))
    }

    @Test
    fun onlyHostEnvelopeControlsGenericStatusAndLabelsLeakNoPayload() {
        assertEquals("调用工具", studioToolTimelineLabel("future_connector_tool"))
        val ordinaryPayload = """{"success":true,"label":"a document filename"}"""
        val knownCall = studioToolTimelineOutcome("read_file", result(false, ordinaryPayload))
        assertEquals(StudioTimelineState.FAILED to null, knownCall)
        assertFalse(knownCall.toString().contains("a document filename"))
        assertEquals(StudioTimelineState.UNCONFIRMED to null, studioToolTimelineOutcome("read_file", null))
        assertEquals(StudioTimelineState.UNCONFIRMED to null,
            studioToolTimelineOutcome("read_file", JsonObject(emptyMap())))
        assertEquals(StudioTimelineState.UNCONFIRMED to null,
            studioToolTimelineOutcome("read_file", buildJsonObject { put("success", "false") }))
        assertEquals(StudioTimelineState.CANCELLED to "任务要求已变更",
            studioToolTimelineOutcome("build_apk", result(false, ordinaryPayload, scopeChanged = true)))
    }

    private fun result(success: Boolean, body: String, scopeChanged: Boolean = false): JsonObject = buildJsonObject {
        put("success", success)
        if (scopeChanged) put("scopeChanged", true)
        put("contentItems", JsonArray(listOf(JsonObject(mapOf(
            "type" to JsonPrimitive("inputText"), "text" to JsonPrimitive(body),
        )))))
    }
}
