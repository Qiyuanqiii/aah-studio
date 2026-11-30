package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioTaskStoreTest {
    @get:Rule val files = TemporaryFolder()

    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/project", "https://example.test/responses", "model")

    @Test fun restoresCompletedTurnsOnlyInTheSameConversationAndScope() {
        val store = store()
        StudioTaskExecution(store, StudioTaskRecord(scope, "first request")).apply {
            start()
            complete("first reply", scope)
        }
        val completed = requireNotNull(store.load())
        assertEquals(StudioTaskStatus.COMPLETED, completed.status)
        assertFalse(completed.canRestart(scope))
        assertEquals("first reply", completed.reply())
        assertEquals(listOf(JsonPrimitive("user"), JsonPrimitive("assistant")),
            completed.forNext("follow-up", scope, false).modelHistory().map { it["role"] })
        assertTrue(completed.forNext("new task", scope, true).modelHistory().isEmpty())
        assertTrue(completed.forNext("new project", scope.copy(target = "content://other"), false).modelHistory().isEmpty())
        assertTrue(completed.forNext("other model", scope.copy(model = "other"), false).modelHistory().isEmpty())
    }

    @Test fun restoresReadReceiptAndConsumesTheSingleColdRestart() {
        val store = store()
        StudioTaskExecution(store, StudioTaskRecord(scope, "read the file")).apply {
            start()
            beforeTool("read_file")
            toolResult("read_file", buildJsonObject { put("path", "Counter.kt") }, buildJsonObject {
                put("success", true)
                put("contentItems", JsonArray(listOf(buildJsonObject { put("text", "original source") })))
            })
        }
        val saved = requireNotNull(store.load())
        assertTrue(saved.canRestart(scope))
        assertFalse(saved.canRestart(null))
        assertFalse(saved.canRestart(scope.copy(endpoint = "https://other.test/responses")))
        StudioTaskExecution(store, saved.copy(restarted = true)).start()
        val resumed = requireNotNull(store.load())
        val items = resumed.modelHistory()
        assertFalse(resumed.canRestart(scope))
        assertEquals(listOf("message", "function_call", "function_call_output").map(::JsonPrimitive), items.map { it["type"] })
        assertEquals(items[1]["call_id"], items[2]["call_id"])
        assertEquals(JsonPrimitive("original source"), items[2]["output"])
    }

    @Test fun neverColdRestartsPotentialSideEffectsOrCancelledTasks() {
        val store = store()
        val execution = StudioTaskExecution(store, StudioTaskRecord(scope, "update the source"))
        execution.start()
        execution.beforeTool("replace_in_file")
        var saved = requireNotNull(store.load())
        assertEquals(StudioTaskStatus.RUNNING, saved.status)
        assertEquals("replace_in_file", saved.sideEffect)
        assertFalse(saved.canRestart(scope))

        execution.finish(StudioTaskStatus.CANCELLED)
        execution.complete("late answer", scope)
        saved = requireNotNull(store.load())
        assertEquals(StudioTaskStatus.CANCELLED, saved.status)
        assertFalse(saved.canRestart(scope))
        assertTrue(saved.modelHistory().isEmpty())
    }

    @Test fun keepsRecentContextWithinTheRelayBudgetForLargeEscapedContent() {
        val store = store()
        val large = "\u0000".repeat(11_000)
        var record = StudioTaskRecord(scope, "start $large")
        repeat(6) { turn ->
            record = record.complete("reply $turn $large", scope).forNext("turn $turn $large", scope, false)
        }
        val run = StudioTaskExecution(store, record)
        run.start()
        repeat(6) { read ->
            run.toolResult("read_file", buildJsonObject { put("path", "$read.txt") }, buildJsonObject {
                put("success", true)
                put("contentItems", JsonArray(listOf(buildJsonObject { put("text", large) })))
            })
        }
        val recovered = JsonArray(requireNotNull(store.load()).copy(restarted = true).modelHistory()).toString()
        assertTrue(recovered.toByteArray(Charsets.UTF_8).size < 400 * 1024)
        assertTrue("reply 5" in recovered)
        assertTrue("5.txt" in recovered)
        assertFalse("reply 0" in recovered)
        assertFalse("0.txt" in recovered)
    }

    private fun store() = StudioTaskStore(files.root.resolve("studio-task.json"))
}
