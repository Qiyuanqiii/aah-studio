package dev.aah.lab

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioLiveTaskScopeTest {
    @get:Rule val files = TemporaryFolder()

    private val project = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/project-a", "https://offline.invalid", "fixture")
    private val empty = JsonObject(emptyMap())
    private val sourcePath = "app/src/main/kotlin/Counter.kt"

    private fun queued(store: StudioTaskStore, scope: StudioTaskScope = project, kind: RunKind = RunKind.MODEL,
                       engine: AgentEngineKind = AgentEngineKind.KOTLIN): StudioTaskExecution {
        val run = StudioRun(kind, scope.target.orEmpty(), ApprovalMode.AUTO, engine = engine)
        return StudioTaskExecution(store, store.start(StudioTaskRecord(scope, "Edit, build and install", run = run)))
    }

    private fun active(store: StudioTaskStore, scope: StudioTaskScope = project, kind: RunKind = RunKind.MODEL,
                       engine: AgentEngineKind = AgentEngineKind.KOTLIN) =
        queued(store, scope, kind, engine).also { assertTrue(it.claim()) }

    private val StudioTaskExecution.runState get() = requireNotNull(record.run)

    private fun StudioTaskExecution.onlyTests() = requestTestsOnly(record.changeId, runState.attempt)

    @Test fun gitMutationsUseDurableReceiptsAndDoNotReplayTheSamePush() = runBlocking {
        val file = File(files.root, "git-actions.json")
        val task = active(StudioTaskStore(file))
        val ledger = StudioToolLedger(task, StudioDevelopment(task), {}, { it }) { null }
        val commitArgs = buildJsonObject { put("message", "First"); put("author_name", "Tester"); put("author_email", "t@example.com") }
        val first = GitPushPlan(GitPushTarget("main", "origin", "https://example.com/a.git", "refs/heads/main"),
            "a".repeat(40), "octocat")
        val ok = buildJsonObject { put("success", true) }
        ledger.before("git_commit", commitArgs, "absent", null)
        ledger.after("git_commit", commitArgs, ok)
        ledger.before("git_push", empty, "absent", null, first)
        // A different workflow rejected at preflight must not settle this request's empty arguments.
        ledger.after("git_push", JsonObject(emptyMap()), buildJsonObject { put("success", false) })
        assertTrue(first.operationId in task.runState.pending)
        ledger.after("git_push", empty, ok)
        for ((name, args) in listOf("git_commit" to commitArgs, "git_push" to empty)) {
            val hold = runCatching { ledger.before(name, args, "absent", null, first.takeIf { name == "git_push" }) }.exceptionOrNull()
            assertEquals(RunPhase.REVIEW, (hold as TaskHold).phase)
        }
        val next = first.copy(commit = "b".repeat(40))
        ledger.before("git_push", empty, "absent", null, next)
        val reopened = requireNotNull(StudioTaskStore(file).load(project, task.record.sessionId)?.run)
        assertEquals("git_push", reopened.pending[next.operationId])
        assertTrue(first.operationId in reopened.executed)
        assertEquals(2, reopened.executed.size)
        assertFalse("octocat" in file.readText())
        assertFalse("example.com/a.git" in file.readText())
    }

    @Test fun gitWriteInterruptionsHoldForReviewWhileConfirmedRejectionsSettle() {
        assertEquals(RunPhase.REVIEW, gitMutationHold("git_commit", ProjectGitRepositoryUncertain("partial", null))?.phase)
        assertEquals(RunPhase.REVIEW, gitMutationHold("git_push", GitPushException(GitPushError.TRANSPORT_FAILED, "unknown"))?.phase)
        assertNull(gitMutationHold("git_push", GitPushException(GitPushError.REJECTED, "rejected")))
        assertNull(gitMutationHold("git_push", GitPushException(GitPushError.CHANGED, "not dispatched")))
        assertNull(gitMutationHold("git_commit", ProjectAccessException("not a repository")))
        assertFalse(allowedInTestScope("git_commit"))
        assertFalse(allowedInTestScope("git_push"))
    }

    @Test fun uncertainGitResultsBypassNormalReceiptsAndSurviveProcessDeath() = runBlocking {
        for (name in listOf("git_commit", "git_push")) {
            val file = File(files.root, "$name.json")
            val task = active(StudioTaskStore(file))
            val ledger = StudioToolLedger(task, StudioDevelopment(task), {}, { it }) { null }
            val plan = GitPushPlan(GitPushTarget("main", "origin", "https://example.invalid/a", "refs/heads/main"),
                "1".repeat(40), "tester")
            val failing = object : SampleTools {
                override fun gitPush(): String = throw GitPushException(GitPushError.TRANSPORT_FAILED, "unknown")
                override fun gitCommit(message: String, authorName: String, authorEmail: String): String =
                    throw ProjectGitRepositoryUncertain("partial", null)
            }
            val call = EngineSession.projectWorkflowDispatch(TaskMode.PROJECT, failing, false, false, emptyList(),
                ledger.coordinator().actor(), {}, onToolResult = ledger::after,
                authorize = { tool, args -> ledger.before(tool, args, "absent", null, plan.takeIf { name == "git_push" }) })
            val args = if (name == "git_push") empty else buildJsonObject {
                put("message", "First"); put("author_name", "Tester"); put("author_email", "t@example.invalid")
            }
            val error = runCatching { call(name, args) }.exceptionOrNull()
            assertEquals(RunPhase.REVIEW, (error as TaskHold).phase)
            val reopened = requireNotNull(StudioTaskStore(file).load(project, task.record.sessionId)?.run)
            assertEquals(name, reopened.pending.values.single())
            assertTrue(reopened.executed.isEmpty())
        }
    }

    @Test fun adjustmentStaysWithItsRunningAttemptAndSurvivesReopen() {
        val file = File(files.root, "tasks.json")
        val store = StudioTaskStore(file)
        val task = active(store)
        val taskB = active(store, project.copy(target = "content://test/tree/project-b"))
        val anotherInA = active(store)
        val taskId = task.record.changeId
        val attempt = task.runState.attempt

        assertTrue(task.record.canRequestTestsOnly)
        assertEquals(StudioTestScopeResult.NOT_RUNNING, task.requestTestsOnly(taskB.record.changeId, attempt))
        assertEquals(StudioTestScopeResult.NOT_RUNNING, task.requestTestsOnly(anotherInA.record.changeId, attempt))
        assertEquals(StudioTestScopeResult.NOT_RUNNING, task.requestTestsOnly(taskId, attempt + 1))
        assertFalse(task.runState.testsOnly)
        assertEquals(StudioTestScopeResult.APPLIED, task.onlyTests())
        assertEquals(StudioTestScopeResult.ALREADY_APPLIED, task.onlyTests())
        assertEquals(taskId, task.record.changeId)
        assertEquals(attempt, task.runState.attempt)
        assertEquals("Edit, build and install", task.record.task)
        assertEquals(RunPhase.ACTIVE, task.record.phase)

        val reopened = StudioTaskStore(file)
        val restored = requireNotNull(reopened.load(project, task.record.sessionId))
        assertTrue(requireNotNull(restored.run).testsOnly)
        assertFalse(requireNotNull(reopened.load(taskB.record.scope, taskB.record.sessionId)?.run).testsOnly)
        assertFalse(requireNotNull(reopened.load(project, anotherInA.record.sessionId)?.run).testsOnly)
        assertNull(restored.forNext("New task", project, true).run)

        task.checkpoint { it.copy(phase = RunPhase.QUEUED) }
        assertTrue(task.claim())
        assertEquals(attempt + 1, task.runState.attempt)
        assertEquals(StudioTestScopeResult.NOT_RUNNING, task.requestTestsOnly(taskId, attempt))
        assertEquals(StudioTestScopeResult.ALREADY_APPLIED, task.onlyTests())
        assertTrue(task.runState.testsOnly)
    }

    @Test fun queuedEndedAndManualTasksDoNotAcceptModelScopeAdjustment() {
        val store = StudioTaskStore(File(files.root, "tasks.json"))
        val waiting = queued(store)
        assertFalse(waiting.record.canRequestTestsOnly)
        assertEquals(StudioTestScopeResult.NOT_RUNNING, waiting.onlyTests())
        assertTrue(waiting.claim())
        waiting.finish(StudioTaskStatus.COMPLETED)
        assertFalse(waiting.record.canRequestTestsOnly)
        assertEquals(StudioTestScopeResult.NOT_RUNNING, waiting.onlyTests())
        for (kind in listOf(RunKind.BUILD, RunKind.TEST)) {
            val local = active(store, kind = kind)
            assertFalse(local.record.canRequestTestsOnly)
            assertEquals(StudioTestScopeResult.NOT_RUNNING, local.onlyTests())
        }
    }

    @Test fun restoredTaskAdmitsLocalTestsAndGradleReadbackButNotWritesOrNewGradleJobs() {
        val file = File(files.root, "tasks.json")
        val store = StudioTaskStore(file)
        val task = active(store)
        assertEquals(StudioTestScopeResult.APPLIED, task.onlyTests())
        val restored = StudioTaskExecution(StudioTaskStore(file), requireNotNull(store.load(project, task.record.sessionId)))

        restored.enforceLiveToolScope("read_file", objectOf("path" to sourcePath))
        restored.enforceLiveToolScope("gradle_job_status", objectOf("job_id" to "known-job"))
        restored.enforceLiveToolScope("gradle_job_log", objectOf("job_id" to "known-job"))
        restored.enforceLiveToolScope("test_project", empty)

        for ((name, args) in listOf(
            "write_file" to objectOf("path" to sourcePath, "content" to "unapproved"),
            "replace_in_file" to objectOf("path" to sourcePath, "old_text" to "old", "new_text" to "new"),
            "build_apk" to empty, "install_project_apk" to empty, "verify_project_ui" to empty,
            "run_project_script" to objectOf("script" to "printf blocked", "path" to ""),
            "gradle_start_job" to gradle("task", ":app:testDebugUnitTest"),
            "gradle_start_job" to gradle("test", ":app:testDebugUnitTest"),
            "gradle_start_job" to gradle("list"),
            "gradle_cancel_job" to objectOf("job_id" to "known-job"),
            "gradle_start_job" to gradle("test", ":app:assembleDebug"),
            "gradle_start_job" to gradle("test", ":app:installDebug"),
            "gradle_start_job" to gradle("test", ":app:connectedDebugAndroidTest"),
            "gradle_start_job" to gradle("test", ":app:testDebugUnitTest", ":app:assembleDebug"),
        )) {
            assertThrows("$name $args was allowed", StudioTaskScopeChanged::class.java) {
                restored.enforceLiveToolScope(name, args)
            }
        }
    }

    @Test fun acceptedInstallationHandoffIsNeverReportedAsWithdrawn() {
        val store = StudioTaskStore(File(files.root, "tasks.json"))
        val before = active(store)
        before.admitProjectInstall()
        assertEquals(StudioTestScopeResult.APPLIED, before.onlyTests())
        assertTrue(before.runState.projectInstallStarted)
        assertTrue(requireNotNull(store.load(before.record.scope, before.record.sessionId)?.run).projectInstallStarted)
        assertThrows(StudioTaskScopeChanged::class.java) { before.admitProjectInstall() }

        val after = active(store)
        assertEquals(StudioTestScopeResult.APPLIED, after.onlyTests())
        assertThrows(StudioTaskScopeChanged::class.java) { after.admitProjectInstall() }
        assertFalse(after.runState.projectInstallStarted)
    }

    @Test fun junitEvidenceCanBeReadBackEvenWhenTheTestPrintsLongDiagnostics() {
        val store = StudioTaskStore(File(files.root, "tasks.json"))
        val task = active(store)
        assertEquals(StudioTestScopeResult.APPLIED, task.onlyTests())
        val development = StudioDevelopment(task)
        development.recordProjectTest(buildJsonObject {
            put("status", "passed"); put("tests_run", 4); put("failures", 0)
            put("diagnostics", "x".repeat(4100))
        }.toString())
        val persisted = requireNotNull(store.load(task.record.scope, task.record.sessionId)?.run)
        assertEquals(ProjectTestReceipt("passed", 4, 0), projectTestReceipt(persisted.fact("liveTestReceipt").orEmpty()))
        assertNotNull(persisted.fact("tests"))
        assertNull(development.continueRepair())
    }

    @Test fun acceptingNewScopeDropsOlderTestsAndRejectsOldCompletion() {
        val store = StudioTaskStore(File(files.root, "tasks.json"))
        val task = active(store)
        val evidence = ProjectTestReceipt("passed", 1, 0)
        StudioDevelopment(task).recordProjectTest(evidence.durableJson())
        assertNotNull(task.runState.fact("liveTestReceipt"))
        assertEquals(StudioTestScopeResult.APPLIED, task.onlyTests())
        assertNull(task.runState.fact("liveTestReceipt"))
        assertNull(task.runState.fact("tests"))
        assertThrows(TaskHold::class.java) { task.complete("Installed", project, testsOnly = false) }
        assertEquals(StudioTaskStatus.RUNNING, task.record.status)
        assertEquals("Edit, build and install", task.record.task)
        assertTrue(task.runState.testsOnly)
    }

    @Test fun bufferedKotlinCallsReuseTheOneCommittedEditAndRunOnlyJvmTests() = runBlocking {
        val store = StudioTaskStore(File(files.root, "tasks.json"))
        val task = active(store)
        val development = StudioDevelopment(task)
        val ledger = StudioToolLedger(task, development, {}, { it }) { null }
        val source = files.newFile("Counter.kt").apply { writeText("fun increment(i: Int) = i") }
        val calls = mutableListOf<String>()
        val denied = mutableListOf<String>()
        val forbiddenImplementations = mutableListOf<String>()
        fun unexpected(name: String): Nothing {
            forbiddenImplementations += name
            error("Prohibited tool executed: $name")
        }
        task.recordGradleJob("previous-test", requireNotNull(project.target))
        var actualTests = 0
        var gradleStatusReads = 0
        val tools = object : SampleTools {
            override fun writeFile(path: String, content: String): String {
                assertEquals(sourcePath, path)
                source.writeText(content)
                calls += "write_file"
                return "saved once"
            }
            override fun readFile(path: String) = source.readText()
            override suspend fun buildApk(): String = unexpected("build_apk")
            override suspend fun startGradleJob(operation: String, tasks: List<String>, testFilter: String): String =
                unexpected("gradle_start_job")
            override suspend fun gradleJobStatus(id: String, waitSeconds: Int): String {
                assertEquals("previous-test", id)
                gradleStatusReads++
                return buildJsonObject {
                    put("job_id", id); put("state", "succeeded")
                    put("tests", 1); put("failures", 0); put("errors", 0); put("skipped", 0)
                }.toString()
            }
            override suspend fun testProject(): String {
                assertNull(task.runState.fact("tests"))
                assertTrue(source.readText().endsWith("i + 1"))
                actualTests++
                calls += "test_project"
                return buildJsonObject {
                    put("status", "passed")
                    put("tests_run", 1); put("failures", 0); put("skipped", 0)
                }.toString()
            }
        }
        val install = extensionTool("install_project_apk", "Fixture system installer") { unexpected("install_project_apk") }
        val dispatch = EngineSession.workflowDispatch(TaskMode.PROJECT, tools, false, true, listOf(install),
            ledger.coordinator().actor(), {}, ledger::after, admitTool = task::enforceLiveToolScope) { name, args ->
            ledger.before(name, args, studioDigest(source.readText()), null)
        }
        val fixed = "fun increment(i: Int) = i + 1"
        val write = objectOf("path" to sourcePath, "content" to fixed)
        val changeId = task.record.changeId
        val attempt = task.runState.attempt
        var count = 0
        val payloads = mutableListOf<JsonObject>()
        val engine = AahEngine { payload ->
            payloads += payload
            when (++count) {
                1 -> JsonArray(listOf(
                    call("saved", "write_file", write),
                    call("replay_saved", "write_file", write),
                    call("packed", "build_apk", empty),
                    call("install", "install_project_apk", empty),
                    call("gradle_install", "gradle_start_job", gradle("test", ":app:installDebug")),
                    call("gradle_unit", "gradle_start_job", gradle("test", ":app:testDebugUnitTest")),
                    call("gradle_status", "gradle_job_status", objectOf("job_id" to "previous-test")),
                    call("local_test", "test_project", empty),
                ))
                2 -> JsonArray(listOf(aahTestMessage("Unit tests finished")))
                else -> error("Unexpected extra model request")
            }
        }
        val names = setOf("write_file", "build_apk", "install_project_apk", "gradle_start_job", "gradle_job_status", "test_project")
        val turn = AgentTurn(model = "fixture", mode = TaskMode.PROJECT, instructions = "fixture", prompt = task.record.task,
            tools = names.map { extensionTool(it, "fixture") { error("unused") }.spec() },
            restoredItems = emptyList(), imageInput = null, accepts = { name, _ -> name in names },
            dispatch = { name, args ->
                try {
                    val output = dispatch(name, args)
                    if (calls == listOf("write_file") && !task.runState.testsOnly) {
                        assertEquals(StudioTestScopeResult.APPLIED, task.requestTestsOnly(changeId, attempt))
                    }
                    receipt(true, output)
                } catch (blocked: WorkflowToolFailure) {
                    denied += name
                    receipt(false, blocked.message.orEmpty())
                }
            }, currentUserAdjustment = { TEST_ONLY_MODEL_UPDATE.takeIf { task.runState.testsOnly } })

        assertEquals(RunResult("completed", "Unit tests finished"), engine.run(turn))
        assertEquals(listOf("write_file", "test_project"), calls)
        assertEquals(listOf("write_file", "build_apk", "install_project_apk", "gradle_start_job", "gradle_start_job"), denied)
        assertTrue(forbiddenImplementations.toString(), forbiddenImplementations.isEmpty())
        assertEquals(1, actualTests)
        assertEquals(1, gradleStatusReads)
        assertEquals(fixed, source.readText())
        assertTrue(task.runState.pending.isEmpty())
        assertEquals(1, task.runState.executed.values.count { it.startsWith("write_file") })
        assertEquals(listOf("previous-test"), task.record.gradleJobs.map { it.jobId })
        assertNull(task.runState.fact("installed"))
        assertNotNull(task.runState.fact("tests"))
        val inputs = payloads.last().getValue("input").jsonArray.map { it.jsonObject }
        assertEquals(1, inputs.count { it["role"] == JsonPrimitive("user") && TEST_ONLY_MODEL_UPDATE in it.toString() })
        val receipts = inputs.filter { it["type"] == JsonPrimitive("function_call_output") }
            .associateBy { it.getValue("call_id").jsonPrimitive.content }
        assertEquals(8, receipts.size)
        assertEquals(JsonPrimitive("saved once"), receipts.getValue("saved")["output"])
        for (id in listOf("replay_saved", "packed", "install", "gradle_install", "gradle_unit")) {
            assertTrue(id, receipts.getValue(id).getValue("output").jsonPrimitive.content.startsWith("Tool failed"))
        }
    }

    private fun objectOf(vararg values: Pair<String, String>) = JsonObject(values.associate { it.first to JsonPrimitive(it.second) })

    private fun gradle(operation: String, vararg tasks: String) = buildJsonObject {
        put("operation", operation)
        put("tasks", buildJsonArray { tasks.forEach { add(JsonPrimitive(it)) } })
    }

    private fun call(id: String, name: String, args: JsonObject) = buildJsonObject {
        put("type", "function_call"); put("call_id", id); put("name", name); put("arguments", args.toString())
    }

    private fun receipt(success: Boolean, output: String) = buildJsonObject {
        put("success", success)
        put("contentItems", buildJsonArray { add(buildJsonObject { put("type", "inputText"); put("text", output) }) })
    }
}
