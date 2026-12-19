package dev.aah.lab

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class StudioLiveProgressIntegrationTest {
    @Test fun modelSnapshotsNeverAppendAnOlderReplyOrReopenAChangedTask() {
        val timeline = StudioTaskTimeline()
        var allowText = true
        val progress = StudioLiveModelProgress(timeline, { it }) { allowText }

        progress.accept(StudioVisibleTextEvent.Started(1))
        progress.accept(StudioVisibleTextEvent.Text(1, "第一段"))
        progress.accept(StudioVisibleTextEvent.Text(1, "第一段\n继续实际内容"))
        assertEquals("第一段\n继续实际内容", timeline.state.value.text)
        progress.accept(StudioVisibleTextEvent.Finished(1, false))
        assertNull(timeline.state.value.text)
        assertEquals(StudioTimelineState.UNCONFIRMED, timeline.state.value.rows.single().state)

        progress.accept(StudioVisibleTextEvent.Started(2))
        progress.accept(StudioVisibleTextEvent.Text(1, "旧请求不应出现"))
        assertNull(timeline.state.value.text)
        progress.accept(StudioVisibleTextEvent.Text(2, "暂时可见"))
        assertEquals("暂时可见", timeline.state.value.text)
        allowText = false
        timeline.invalidateText()
        progress.accept(StudioVisibleTextEvent.Text(2, "范围已变"))
        progress.accept(StudioVisibleTextEvent.Started(3))
        progress.accept(StudioVisibleTextEvent.Text(3, "重试仍不外露"))
        progress.accept(StudioVisibleTextEvent.Finished(2, true))
        assertNull(timeline.state.value.text)
        assertEquals(StudioTimelineState.WAITING, timeline.state.value.rows.last().state)
        progress.accept(StudioVisibleTextEvent.Finished(3, true))
        assertEquals(StudioTimelineState.PASSED, timeline.state.value.rows.last().state)
        assertNull(timeline.state.value.text)
    }

    @Test fun realWorkflowOnlyObservesAToolAfterItsAuthorizationCompletes() = runBlocking {
        val timeline = StudioTaskTimeline()
        val prompting = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Boolean>()
        var action = 0
        val dispatch = fixture(timeline, {
            prompting.complete(Unit)
            if (!answer.await()) throw ToolApprovalDenied("尚未许可")
        }) {
            // This is the real action boundary; before it enters, no running tool row may exist.
            assertEquals(StudioTimelineState.RUNNING, timeline.state.value.rows.single().state)
            action++
            "saved"
        }
        val submit = async { dispatch("write_file", fileArgs) }
        prompting.await()
        assertTrue(timeline.state.value.rows.isEmpty())
        assertEquals(0, action)
        answer.complete(true)
        assertEquals("saved", submit.await())
        assertEquals(1, action)
        assertEquals(StudioTimelineState.PASSED, timeline.state.value.rows.single().state)
        assertFalse(timeline.state.value.rows.single().toString().contains("ordinary private source marker"))
    }

    @Test fun rejectedAndIncompleteToolsNeverAppearAsRunningButActualFailureIsRecorded() = runBlocking {
        val timeline = StudioTaskTimeline()
        var opened = false
        val rejected = fixture(timeline, { throw ToolApprovalDenied("尚未许可") }) { opened = true; "saved" }
        assertTrue(runCatching { rejected("write_file", fileArgs) }.exceptionOrNull() is ToolApprovalDenied)
        assertTrue(runCatching { rejected("write_file", JsonObject(emptyMap())) }.exceptionOrNull() is WorkflowToolFailure)
        assertFalse(opened)
        assertTrue(timeline.state.value.rows.isEmpty())

        val failure = fixture(timeline, {}) { throw IOException("ordinary private diagnostic marker") }
        assertTrue(runCatching { failure("write_file", fileArgs) }.exceptionOrNull() is WorkflowToolFailure)
        val row = timeline.state.value.rows.single()
        assertEquals(StudioTimelineState.FAILED, row.state)
        assertFalse(row.toString().contains("ordinary private diagnostic marker"))
    }

    @Test fun actualDispatchOnlyMarksMeasuredAssertionFailuresInTheObserver() = runBlocking {
        val observed = mutableListOf<StudioTimelineOutcome>()
        var returned: JsonObject? = null
        var action: suspend () -> String = { throw ProjectUiAssertionFailed("measured negative assertion") }
        val dispatch = EngineSession.workflowDispatch(
            TaskMode.PROJECT, object : SampleTools {}, enableProjectScripts = false, enableGradleJobs = false,
            extensionTools = listOf(extensionTool("verify_project_ui", "synthetic test") { action() }),
            gate = ProjectToolCoordinator().actor(), log = {}, onToolResult = { _, _, value -> returned = value },
            toolStarted = { name -> { result -> observed += studioToolTimelineOutcome(name, result) } },
            authorize = { _, _ -> },
        )
        val args = buildJsonObject {}
        assertTrue(runCatching { dispatch("verify_project_ui", args) }.exceptionOrNull() is WorkflowToolFailure)
        assertEquals(StudioTimelineState.FAILED, observed.single().state)
        assertFalse(requireNotNull(returned).containsKey(PROJECT_UI_ASSERTION_FAILED))

        action = { throw IllegalStateException("target window no longer available") }
        assertTrue(runCatching { dispatch("verify_project_ui", args) }.exceptionOrNull() is WorkflowToolFailure)
        assertEquals(StudioTimelineState.UNCONFIRMED, observed.last().state)
        action = { """{"snapshot":"00000000-0000-0000-0000-000000000001","nodes":[]}""" }
        assertTrue(dispatch("verify_project_ui", args).contains("snapshot"))
        assertEquals(StudioTimelineState.OBSERVED, observed.last().state)
        action = { throw kotlinx.coroutines.CancellationException("pause fixture") }
        assertTrue(runCatching { dispatch("verify_project_ui", args) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(StudioTimelineState.UNCONFIRMED, observed.last().state)
    }

    private val fileArgs = buildJsonObject {
        put("path", "example.txt")
        put("content", "ordinary private source marker")
    }

    private fun fixture(
        timeline: StudioTaskTimeline,
        authorize: suspend (String) -> Unit,
        write: () -> String,
    ): suspend (String, JsonObject) -> String = EngineSession.workflowDispatch(
        TaskMode.PROJECT,
        object : SampleTools {
            override fun writeFile(path: String, content: String): String = write()
        },
        enableProjectScripts = false, enableGradleJobs = false, extensionTools = emptyList(),
        gate = ProjectToolCoordinator().actor(), log = {}, onToolResult = { _, _, _ -> },
        toolStarted = { name ->
            val id = timeline.begin(studioToolTimelineLabel(name), StudioTimelineState.RUNNING)
            val finish: (JsonObject?) -> Unit = { result ->
                val (state, detail, junit) = studioToolTimelineOutcome(name, result)
                timeline.finish(id, state, detail, junit)
                Unit
            }
            finish
        },
        authorize = { name, _ -> authorize(name) },
    )
}
