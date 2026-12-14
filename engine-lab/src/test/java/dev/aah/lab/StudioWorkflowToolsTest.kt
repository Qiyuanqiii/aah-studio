package dev.aah.lab

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioWorkflowToolsTest {
    @Test fun workflowBranchesOnJobStatusAndReturnsDiagnostics() = runBlocking {
        val status = """{"state":"failed","exit_code":1}"""
        val diagnostics = "ExampleTest.assertTitle expected welcome 🧪"
        val calls = mutableListOf<String>()
        val output = runStudioWorkflow(
            SCRIPT,
            setOf("gradle_job_status", "gradle_job_log"),
            runProjectTool = { name, arguments ->
                assertEquals("known-job", arguments.getValue("job_id").jsonPrimitive.content)
                calls += name
                if (name == "gradle_job_status") status else diagnostics
            },
        ) { script, input ->
            assertEquals(SCRIPT, script)
            val previous = input.getValue("results").jsonArray
            when (input.getValue("stage").jsonPrimitive.int) {
                0 -> {
                    assertTrue(previous.isEmpty())
                    """{"calls":[{"name":"gradle_job_status","arguments":{"job_id":"known-job"}}],"state":"known-job"}"""
                }
                1 -> {
                    assertEquals("known-job", input.getValue("state").jsonPrimitive.content)
                    assertEquals(status, previous.single().jsonObject.getValue("text").jsonPrimitive.content)
                    """{"calls":[{"name":"gradle_job_log","arguments":{"job_id":"known-job"}}]}"""
                }
                else -> """{"done":${previous.single().jsonObject.getValue("text")}}"""
            }
        }
        assertEquals(listOf("gradle_job_status", "gradle_job_log"), calls)
        assertEquals(diagnostics, Json.parseToJsonElement(output).jsonPrimitive.content)
    }

    @Test fun validatesEveryToolInTheBatchBeforeDispatching() {
        var dispatched = false
        val failure = assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                runStudioWorkflow(SCRIPT, setOf("read_file"), runProjectTool = { _, _ ->
                    dispatched = true
                    "fixture"
                }) { _, _ ->
                    """{"calls":[{"name":"read_file","arguments":{"path":"README.md"}},{"name":"write_file","arguments":{}}]}"""
                }
            }
        }
        assertTrue(failure.message.orEmpty().contains("write_file"))
        assertFalse(dispatched)
    }

    @Test fun stopsAtTheTotalToolCallLimit() {
        var dispatched = 0
        val calls = List(4) { """{"name":"list_files","arguments":{}}""" }.joinToString()
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                runStudioWorkflow(SCRIPT, setOf("list_files"), runProjectTool = { _, _ ->
                    dispatched++
                    "fixture"
                }) { _, _ -> """{"calls":[$calls]}""" }
            }
        }
        assertEquals(12, dispatched)
    }

    @Test fun aWorkflowCanUseItsWholeBudgetOneCallAtATime() = runBlocking {
        var dispatched = 0
        val output = runStudioWorkflow(SCRIPT, setOf("list_files"), { _, _ ->
            dispatched++
            "file names"
        }) { _, input ->
            if (input.getValue("stage").jsonPrimitive.int == 12) """{"done":true}"""
            else """{"calls":[{"name":"list_files","arguments":{}}]}"""
        }
        assertEquals("true", output)
        assertEquals(12, dispatched)
    }

    @Test fun aRepeatedSuccessfulWriteStopsBeforeTheSecondDispatch() {
        var writes = 0
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                runStudioWorkflow(SCRIPT, setOf("write_file"), { _, _ ->
                    writes++
                    "saved"
                }) { _, _ -> WRITE_STEP }
            }
        }
        assertEquals(1, writes)
        assertTrue(failure.message.orEmpty().contains("read_file"))
    }

    @Test fun aWorkflowCanRetryTheSameWriteAfterAFailure() = runBlocking {
        var attempts = 0
        val output = runStudioWorkflow(SCRIPT, setOf("write_file"), { _, _ ->
            if (++attempts == 1) throw WorkflowToolFailure("Write failed")
            "saved"
        }) { _, input ->
            val success = input.getValue("results").jsonArray.singleOrNull()
                ?.jsonObject?.getValue("success")?.jsonPrimitive?.boolean
            if (success == true) """{"done":true}""" else WRITE_STEP
        }
        assertEquals(2, attempts)
        assertEquals("true", output)
    }

    @Test fun workflowDispatchUsesTheSameSchemaAndApprovalsForEditsAndBuilds() = runBlocking {
        val approved = mutableListOf<String>()
        val executed = mutableListOf<String>()
        val reported = mutableListOf<Boolean>()
        val dispatch = EngineSession.workflowDispatch(
            TaskMode.PROJECT,
            object : SampleTools {
                override fun writeFile(path: String, content: String): String {
                    executed += "$path=$content"
                    return "saved"
                }
                override suspend fun buildApk(): String {
                    executed += "build"
                    return "built"
                }
            },
            enableProjectScripts = false, enableGradleJobs = false, extensionTools = emptyList(),
            gate = ProjectToolCoordinator().actor(), log = {},
            onToolResult = { _, _, result -> reported += result.getValue("success").jsonPrimitive.boolean },
            authorize = { name, _ -> approved += name },
        )
        val result = runStudioWorkflow(SCRIPT, setOf("write_file", "build_apk"), dispatch) { _, input ->
            if (input["stage"] == JsonPrimitive(0)) {
                """{"calls":[{"name":"write_file","arguments":{"path":"App.kt","content":1}},
                    {"name":"write_file","arguments":{"path":"App.kt","content":"new source"}},{"name":"build_apk","arguments":{}}]}"""
            } else "{\"done\":${input["results"]}}"
        }
        val results = Json.parseToJsonElement(result).jsonArray
        assertEquals(listOf(false, true, true), reported)
        assertEquals(reported, results.map { it.jsonObject.getValue("success").jsonPrimitive.boolean })
        assertEquals(listOf("write_file", "build_apk"), approved)
        assertEquals(listOf("App.kt=new source", "build"), executed)
    }

    @Test fun workflowDenialStopsTheRemainingCalls() {
        var nextAction = false
        assertThrows(ToolApprovalDenied::class.java) {
            runBlocking {
                runStudioWorkflow(SCRIPT, setOf("write_file", "build_apk"), { name, _ ->
                    if (name == "write_file") throw ToolApprovalDenied("declined")
                    nextAction = true
                    "built"
                }) { _, _ ->
                    """{"calls":[{"name":"write_file","arguments":{}},{"name":"build_apk","arguments":{}}]}"""
                }
            }
        }
        assertFalse(nextAction)
    }

    @Test fun rejectsDeeplyNestedScriptOutput() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                runStudioWorkflow(SCRIPT, emptySet(), runProjectTool = { _, _ -> error("unexpected call") }) { _, _ ->
                    """{"done":${"[".repeat(2000)}null${"]".repeat(2000)}}"""
                }
            }
        }
        assertTrue(failure.message.orEmpty().contains("nested too deeply"))
    }

    @Test fun oversizedStateStopsTheEntireBatchWithoutReplayingThePreviousWrite() {
        var writes = 0
        val state = "<html>" + "文".repeat(6_000) + "</html>"
        val failure = assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                runStudioWorkflow(SCRIPT, setOf("write_file"), { _, _ ->
                    writes++
                    "saved"
                }) { _, input ->
                    if (input["stage"] == JsonPrimitive(0)) WRITE_STEP
                    else """{"calls":[{"name":"write_file","arguments":{"path":"B.kt","content":"b"}}],"state":"$state"}"""
                }
            }
        }
        assertEquals(1, writes)
        val message = failure.message.orEmpty()
        assertTrue("16384" in message && "Do not repeat" in message)
        assertTrue("search_project" in message && "read_project_lines" in message)
        assertFalse("<html>" in message)
    }

    @Test fun exactStageByteLimitStillReturnsTheOriginalValue() = runBlocking {
        val html = "<html>" + "🧪".repeat(4_090) + "</html>"
        val step = """{"done":"$html"}"""
        assertEquals(16 * 1024, step.toByteArray().size)
        val result = runStudioWorkflow(SCRIPT, emptySet(), { _, _ -> error("unexpected call") }) { _, _ -> step }
        assertEquals(JsonPrimitive(html).toString(), result)
    }

    @Test fun runsBothQuestionsTogetherAndReturnsTheActualStatusesInOrder() = runBlocking {
        val started = Channel<String>(2)
        val answers = Channel<Unit>()
        val oversized = "中文🧪\n\"".repeat(3_000)
        val research = async {
            runStudioParallelResearch(researchTasks) { task ->
                started.send(task)
                answers.receive()
                if (task == "First question") RunResult("completed", oversized)
                else error("Selected file could not be read")
            }
        }
        val output = withTimeout(5_000) {
            assertEquals(setOf("First question", "Second question"), setOf(started.receive(), started.receive()))
            repeat(2) { answers.send(Unit) }
            research.await()
        }

        val results = Json.parseToJsonElement(output).jsonObject.getValue("results").jsonArray.map { it.jsonObject }
        val message = results[0].getValue("message").jsonPrimitive.content
        assertEquals(listOf(1, 2), results.map { it.getValue("task").jsonPrimitive.int })
        assertEquals(listOf("completed", "failed"), results.map { it.getValue("status").jsonPrimitive.content })
        assertEquals("Selected file could not be read", results[1].getValue("message").jsonPrimitive.content)
        assertTrue(results[0].getValue("truncated").jsonPrimitive.boolean)
        assertTrue(oversized.startsWith(message))
        assertEquals(message, message.toByteArray(Charsets.UTF_8).decodeToString(throwOnInvalidSequence = true))
        assertTrue(output.toByteArray(Charsets.UTF_8).size <= STUDIO_WORKFLOW_STAGE_BYTES)
    }

    @Test fun cancelsBothScopedResearchTurnsWithTheParent() = runBlocking {
        val started = Channel<Unit>(2)
        var ended = 0
        val research = launch {
            runStudioParallelResearch(researchTasks) {
                try {
                    started.send(Unit)
                    awaitCancellation()
                } finally {
                    ended++
                }
            }
        }
        withTimeout(5_000) {
            repeat(2) { started.receive() }
            research.cancelAndJoin()
        }
        assertEquals(2, ended)
    }

    @Test fun denialCancelsTheSiblingAndReachesTheParent() {
        val siblingReady = CompletableDeferred<Unit>()
        var siblingCancelled = false
        assertThrows(ToolApprovalDenied::class.java) {
            runBlocking {
                withTimeout(5_000) {
                    runStudioParallelResearch(researchTasks) { task ->
                        if (task == "First question") {
                            siblingReady.await()
                            throw ToolApprovalDenied("declined")
                        } else {
                            try {
                                siblingReady.complete(Unit)
                                awaitCancellation()
                            } finally {
                                siblingCancelled = true
                            }
                        }
                    }
                }
            }
        }
        assertTrue(siblingCancelled)
    }

    @Test fun parallelAgentsCannotOverwriteAnotherAgentsFileWithoutARead() = runBlocking {
        val coordinator = ProjectToolCoordinator()
        val parent = coordinator.actor()
        val first = coordinator.actor()
        val second = coordinator.actor()
        val target = buildJsonObject { put("path", "App.kt") }
        first.invoke("read_file", target, {}) { "original" }
        second.invoke("read_file", target, {}) { "original" }
        first.invoke("write_file", target, {}) { "saved first edit" }
        for (actor in listOf(parent, second)) {
            val conflict = runCatching {
                actor.invoke("write_file", target, { error("Stale edits must not prompt") }) { error("must not overwrite") }
            }.exceptionOrNull()
            assertTrue(conflict is ProjectFileChanged)
        }
        second.invoke("write_file", JsonObject(mapOf("path" to JsonPrimitive("Other.kt"))), {}) { "saved other file" }
        second.invoke("read_project_lines", target, {}) { "first edit" }
        assertEquals("saved second edit", second.invoke("write_file", target, {}) { "saved second edit" })
    }

    private val researchTasks = JsonArray(listOf(JsonPrimitive("First question"), JsonPrimitive("Second question")))

    private companion object {
        const val SCRIPT = "(step) => ({ done: null })"
        const val WRITE_STEP = """{"calls":[{"name":"write_file","arguments":{"path":"App.kt","content":"new source"}}]}"""
    }
}
