package dev.aah.lab

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioAgentInteractionTest {
    @get:Rule val files = TemporaryFolder()

    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/test", "https://test.invalid/responses", "test")
    private val controller = StudioAgentInteractionController()

    @Test fun pausesForAChoiceAndSavesTheActualAnswer(): Unit = runBlocking {
        val execution = execution()
        execution.beforeTool(STUDIO_ASK_USER_QUESTION)
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            tool(execution, STUDIO_ASK_USER_QUESTION).execute(args("""{
                "question":"Which branch?",
                "choices":[{"label":"main"},{"label":"release","description":"The maintenance branch"}]
            }"""))
        }
        try {
            val question = controller.pending.value as StudioAgentQuestion
            assertFalse(call.isCompleted)
            assertEquals(question, store().load()?.agentProgress?.question)
            assertFalse(requireNotNull(store().load()).canRestart(scope))
            assertFalse(controller.answerQuestion("expired", 0, ""))
            assertFalse(controller.answerQuestion(question.id, 2, ""))
            assertTrue(controller.answerQuestion(question.id, 1, ""))
            assertFalse(controller.answerQuestion(question.id, 0, ""))
            assertEquals(JsonPrimitive("release"), args(call.await()).getValue("answer").jsonObject["text"])
            assertEquals(StudioAgentAnswer("release", 1), store().load()?.agentProgress?.question?.answer)
            assertNull(controller.pending.value)
        } finally {
            call.cancelAndJoin()
        }
    }

    @Test fun cancelsAnUnansweredPromptAndAcceptsFreeTextInAnotherTask(): Unit = runBlocking {
        val execution = execution()
        val ask = tool(execution, STUDIO_ASK_USER_QUESTION)
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            ask.execute(args("""{"question":"What is the expected output?","choices":[]}"""))
        }
        val unanswered = controller.pending.value as StudioAgentQuestion
        call.cancelAndJoin()
        execution.finish(StudioTaskStatus.CANCELLED)
        assertNull(controller.pending.value)
        assertNull(store().load()?.agentProgress?.question?.answer)
        assertFalse(controller.answerQuestion(unanswered.id, null, "late answer"))

        val next = StudioTaskExecution(store(), execution.record.forNext("Continue", scope, false)).apply { start() }
        val nextCall = async(start = CoroutineStart.UNDISPATCHED) {
            tool(next, STUDIO_ASK_USER_QUESTION).execute(args("""{"question":"What is the expected output?","choices":[]}"""))
        }
        try {
            val question = controller.pending.value as StudioAgentQuestion
            assertNotEquals(unanswered.id, question.id)
            assertFalse(controller.answerQuestion(question.id, null, "  "))
            assertTrue(controller.answerQuestion(question.id, null, "Line one\nLine two"))
            assertEquals(JsonPrimitive("Line one\nLine two"), args(nextCall.await()).getValue("answer").jsonObject["text"])
            assertEquals(StudioAgentAnswer("Line one\nLine two"), store().load()?.agentProgress?.question?.answer)
        } finally {
            nextCall.cancelAndJoin()
        }
    }

    @Test fun unicodeQuestionAtItsLimitsCanBeRestoredAndAnswered(): Unit = runBlocking {
        val question = "𠮷".repeat(400)
        val label = "𠮷".repeat(72)
        val description = "📚".repeat(180)
        val task = multiProjectTask()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { tool(task, STUDIO_ASK_USER_QUESTION).execute(questionArgs(question, label, description)) }
        }
        val original = controller.pending.value as StudioAgentQuestion
        controller.detach()
        assertTrue(pending.await().exceptionOrNull() is TaskHold)
        val resumed = reopen(task)
        val restoring = async(start = CoroutineStart.UNDISPATCHED) { controller.restore(resumed) }
        try {
            val restored = controller.pending.value as StudioAgentQuestion
            assertNotEquals(original.id, restored.id)
            assertEquals(question, restored.question)
            assertEquals(listOf(StudioAgentChoice(label, description)), restored.choices)
            assertTrue(controller.answerQuestion(restored.id, 0, ""))
            restoring.await()
            assertEquals(StudioAgentAnswer(label, 0), store().load()?.agentProgress?.question?.answer)
        } finally { restoring.cancelAndJoin() }
    }

    @Test fun questionAndChoiceLimitsStillRejectOneExtraCodePoint(): Unit = runBlocking {
        // A timeout instead of an indefinite wait if an invalid prompt is ever admitted.
        val ask = StudioAgentInteractionController(0).tools(execution()).single { it.name == STUDIO_ASK_USER_QUESTION }
        for (args in listOf(
            questionArgs("𠮷".repeat(400) + "A", "好", "说明"),
            questionArgs("选一个", "𠮷".repeat(72) + "A", "说明"),
            questionArgs("选一个", "好", "📚".repeat(180) + "A"),
        )) {
            assertTrue(runCatching { ask.execute(args) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertNull(store().load()?.agentProgress?.question)
    }

    @Test fun customUnicodeAnswerMatchesTheFormAndRoundTripsWithoutNormalizing(): Unit = runBlocking {
        val ask = tool(execution(), STUDIO_ASK_USER_QUESTION)
        val call = async(start = CoroutineStart.UNDISPATCHED) { ask.execute(args("""{"question":"答复","choices":[]}""")) }
        try {
            val prompt = controller.pending.value as StudioAgentQuestion
            // The decomposed é consumes two code points, the supplementary ideograph and emoji one each.
            val answer = "𠮷".repeat(797) + "📚e\u0301"
            val tooLong = answer + "!"
            assertFalse(StudioQuestionSelection(0, 0, tooLong, false).canSubmit)
            assertFalse(controller.answerQuestion(prompt.id, null, tooLong))
            assertTrue(StudioQuestionSelection(0, 0, answer, false).canSubmit)
            assertTrue(controller.answerQuestion(prompt.id, null, answer))
            assertEquals(JsonPrimitive(answer), args(call.await()).getValue("answer").jsonObject["text"])
            assertEquals(StudioAgentAnswer(answer), store().load()?.agentProgress?.question?.answer)
        } finally { call.cancelAndJoin() }
    }

    // Exercise the tool entry points, not a UTF-16 helper in isolation.
    private fun mixedText(limit: Int) = "項𠮷".repeat(limit / 2)

    private fun progressArgs(goal: String, item: String) = buildJsonObject {
        put("goal", goal)
        put("todos", buildJsonArray { add(buildJsonObject { put("text", item); put("status", "pending") }) })
    }

    private fun planArgs(summary: String, step: String) = buildJsonObject {
        put("summary", summary)
        put("steps", buildJsonArray { add(JsonPrimitive(step)) })
    }

    @Test fun progressAcceptsUnicodeAtSchemaBoundariesAndRejectsOverflowAtomically(): Unit = runBlocking {
        val task = execution()
        val progress = tool(task, STUDIO_UPDATE_TASK_PROGRESS)
        val goal = mixedText(300)
        val item = mixedText(160)
        progress.execute(progressArgs(goal, item))
        val saved = requireNotNull(store().load()).agentProgress
        assertEquals(goal, saved.goal)
        assertEquals(listOf(StudioAgentTodo(item, StudioAgentTodoStatus.PENDING)), saved.todos)
        for (tooLong in listOf(progressArgs(goal + "字", item), progressArgs("替换", item + "字"))) {
            assertTrue(runCatching { progress.execute(tooLong) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(saved, requireNotNull(store().load()).agentProgress)
        }
    }

    @Test fun planUnicodeBoundariesSurviveApprovalAndReopenWhileInvalidRevisionsLeaveItAlone(): Unit = runBlocking {
        val task = multiProjectTask()
        val summary = mixedText(300)
        val step = mixedText(220)
        val review = tool(task, STUDIO_REQUEST_PLAN_REVIEW)
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { review.execute(planArgs(summary, step)) }
        }
        try {
            val plan = requireNotNull(controller.pending.value as? StudioAgentPlan)
            assertTrue(controller.reviewPlan(plan.id, true))
            assertEquals(JsonPrimitive("approved"), args(awaiting.await().getOrThrow())["status"])
        } finally { awaiting.cancelAndJoin() }
        val restored = reopen(task)
        controller.restore(restored)
        assertNull(controller.pending.value)
        val saved = requireNotNull(restored.record.agentProgress.plan)
        assertEquals(summary, saved.summary)
        assertEquals(listOf(step), saved.steps)
        assertEquals(StudioAgentPlanReview.APPROVED, saved.review)

        // No valid prompt should ever block this regression when an overlong revision slips through.
        val limited = StudioAgentInteractionController(0).tools(restored).single { it.name == STUDIO_REQUEST_PLAN_REVIEW }
        for (tooLong in listOf(planArgs(summary + "字", step), planArgs("替换", step + "字"))) {
            assertTrue(runCatching { limited.execute(tooLong) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(saved, requireNotNull(store().load()).agentProgress.plan)
        }
    }

    private fun questionArgs(question: String, label: String, description: String) = buildJsonObject {
        put("question", question)
        put("choices", buildJsonArray { add(buildJsonObject { put("label", label); put("description", description) }) })
    }

    @Test fun planWaitsForApprovalAndRevisedPlanCanBeRejected(): Unit = runBlocking {
        val execution = execution()
        execution.beforeTool(STUDIO_REQUEST_PLAN_REVIEW)
        val review = tool(execution, STUDIO_REQUEST_PLAN_REVIEW)
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            review.execute(args("""{"summary":"Fix the counter","steps":["Reproduce the result","Update the counter","Run focused tests"]}"""))
        }
        val approved = try {
            val plan = controller.pending.value as StudioAgentPlan
            assertFalse(call.isCompleted)
            assertEquals(StudioAgentPlanReview.PENDING, store().load()?.agentProgress?.plan?.review)
            assertThrows(ToolApprovalDenied::class.java) { execution.beforeTool("write_file") }
            assertTrue(controller.reviewPlan(plan.id, approved = true))
            assertEquals(JsonPrimitive("approved"), args(call.await())["status"])
            val stored = requireNotNull(store().load())
            assertEquals(StudioAgentPlanReview.APPROVED, stored.agentProgress.plan?.review)
            assertFalse(stored.canRestart(scope))
            assertNull(stored.sideEffect)
            execution.beforeTool("write_file")
            plan
        } finally {
            call.cancelAndJoin()
        }

        val revision = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { review.execute(args("""{"summary":"Replace the counter","steps":["Write a replacement"]}""")) }
        }
        try {
            val current = controller.pending.value as StudioAgentPlan
            assertFalse(controller.reviewPlan(approved.id, approved = true))
            assertTrue(controller.reviewPlan(current.id, approved = false))
            assertTrue(revision.await().exceptionOrNull() is ToolApprovalDenied)
            assertEquals(StudioAgentPlanReview.REJECTED, store().load()?.agentProgress?.plan?.review)
            assertThrows(ToolApprovalDenied::class.java) { execution.beforeTool("write_file") }
        } finally {
            revision.cancelAndJoin()
        }
    }

    @Test fun staleTodoDoesNotImplyTheTaskIsStillRunningOrFinishedTheStep() {
        assertEquals("进行中", StudioTaskStatus.RUNNING.inProgressTodoLabel())
        assertEquals("已中断", StudioTaskStatus.FAILED.inProgressTodoLabel())
        assertEquals("已中断", StudioTaskStatus.INTERRUPTED.inProgressTodoLabel())
        assertEquals("已取消", StudioTaskStatus.CANCELLED.inProgressTodoLabel())
        assertEquals("未确认", StudioTaskStatus.COMPLETED.inProgressTodoLabel())
    }

    @Test fun preservesProgressAndDeliveryWithinTheScopeAndConversation(): Unit = runBlocking {
        val execution = execution()
        execution.beforeTool(STUDIO_UPDATE_TASK_PROGRESS)
        tool(execution, STUDIO_UPDATE_TASK_PROGRESS).execute(args("""{
            "goal":"Fix a counter bug","todos":[{"text":"Reproduce failure","status":"completed"},
            {"text":"Update counter","status":"in_progress"}]
        }"""))
        assertTrue(requireNotNull(store().load()).canRestart(scope))
        val progress = args(tool(execution, STUDIO_READ_TASK_PROGRESS).execute(buildJsonObject {})).getValue("progress").jsonObject
        assertEquals(JsonPrimitive("Fix a counter bug"), progress["goal"])
        assertEquals(listOf(StudioAgentTodoStatus.COMPLETED, StudioAgentTodoStatus.IN_PROGRESS),
            store().load()?.agentProgress?.todos?.map { it.status })

        execution.beforeTool("present")
        val delivery = buildJsonObject { put("verified", "testCounter") }
        execution.recordDelivery(delivery)
        assertThrows(IllegalArgumentException::class.java) {
            execution.recordDelivery(buildJsonObject { put("large", "验".repeat(3_000)) })
        }
        assertEquals(delivery, execution.records.value.delivery)
        execution.complete("Counter fixed", scope)

        val saved = requireNotNull(store().load())
        val followUp = saved.forNext("Verify again", scope, false)
        assertEquals(saved.agentProgress, followUp.agentProgress)
        assertEquals(delivery, followUp.delivery)
        val fresh = saved.forNext("Another task", scope, true)
        assertTrue(fresh.agentProgress.isEmpty)
        assertNull(fresh.delivery)
        val other = saved.forNext("Another project", scope.copy(target = "content://other"), false)
        assertTrue(other.agentProgress.isEmpty)
        assertNull(other.delivery)
    }

    private fun multiProjectTask(): StudioTaskExecution {
        val a = StudioProjectRoot.newGrant("a", "Same", requireNotNull(scope.target), 1L)
        val b = StudioProjectRoot.newGrant("b", "Same", "content://test/tree/second", 1L)
        return StudioTaskExecution(store(), StudioTaskRecord(scope, "Fix both",
            run = StudioRun(RunKind.MODEL, "Same", ApprovalMode.AUTO), projects = StudioTaskProjects(a, listOf(b)))).apply {
            start()
            assertTrue(claim())
        }
    }

    private fun reopen(task: StudioTaskExecution): StudioTaskExecution {
        task.checkpoint { it.copy(phase = RunPhase.QUEUED) }
        return StudioTaskExecution(store(), requireNotNull(store().load())).apply { assertTrue(claim()) }
    }

    @Test fun restoresTimedOutMultiProjectQuestionWithFreshIdBeforeContinuing(): Unit = runBlocking {
        val task = multiProjectTask()
        val expiring = StudioAgentInteractionController(promptTimeoutMillis = 0)
        val ask = expiring.tools(task).single { it.name == STUDIO_ASK_USER_QUESTION }
        val timeout = runCatching { ask.execute(args("""{"question":"Which project?","choices":[]}""")) }.exceptionOrNull()
        assertEquals(RunPhase.WAITING, (timeout as TaskHold).phase)
        val old = requireNotNull(task.record.agentProgress.question)
        assertNull(expiring.pending.value)
        val resumed = reopen(task)
        val next = async(start = CoroutineStart.UNDISPATCHED) { controller.restore(resumed) }
        try {
            val fresh = controller.pending.value as StudioAgentQuestion
            assertNotEquals(old.id, fresh.id)
            assertFalse(next.isCompleted)
            assertFalse(controller.answerQuestion(old.id, null, "stale"))
            assertTrue(controller.answerQuestion(fresh.id, null, "secondary"))
            next.await()
            assertEquals("secondary", store().load()?.agentProgress?.question?.answer?.text)
            assertEquals(RunPhase.ACTIVE, resumed.record.phase)
            assertEquals(0, resumed.record.run?.requests)
        } finally { next.cancelAndJoin() }
    }

    @Test fun detachedMultiProjectPlanMustBeReviewedAgainAndRejectionSurvivesRestart(): Unit = runBlocking {
        val task = multiProjectTask()
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { tool(task, STUDIO_REQUEST_PLAN_REVIEW).execute(args("""{"summary":"Both","steps":["Edit"]}""")) }
        }
        val old = controller.pending.value as StudioAgentPlan
        controller.detach()
        assertEquals(RunPhase.WAITING, (call.await().exceptionOrNull() as TaskHold).phase)
        val resumed = reopen(task)
        val review = async(start = CoroutineStart.UNDISPATCHED) { runCatching { controller.restore(resumed) } }
        try {
            val plan = controller.pending.value as StudioAgentPlan
            assertNotEquals(old.id, plan.id)
            assertFalse(controller.reviewPlan(old.id, approved = true))
            assertTrue(controller.reviewPlan(plan.id, approved = false))
            assertTrue(review.await().exceptionOrNull() is ToolApprovalDenied)
            assertEquals(StudioAgentPlanReview.REJECTED, store().load()?.agentProgress?.plan?.review)
            val afterCrash = reopen(resumed)
            assertTrue(runCatching { controller.restore(afterCrash) }.exceptionOrNull() is ToolApprovalDenied)
            assertThrows(ToolApprovalDenied::class.java) { afterCrash.beforeTool("write_file") }
            assertEquals(0, afterCrash.record.run?.requests)
        } finally { review.cancelAndJoin() }
    }

    @Test fun narrowingDuringRestoredPlanDropsBothStalePrompts(): Unit = runBlocking {
        val task = multiProjectTask()
        val id = task.record.changeId
        task.updateAgentProgress { it.copy(
            plan = StudioAgentPlan("old-plan", id, "Edit", listOf("Write")),
            question = StudioAgentQuestion("old-question", id, "Which file?", emptyList())) }
        val resumed = reopen(task)
        val review = async(start = CoroutineStart.UNDISPATCHED) { controller.restore(resumed) }
        try {
            val old = requireNotNull(controller.pending.value).id
            assertEquals(StudioTestScopeResult.APPLIED, resumed.requestTestsOnly(id, resumed.record.run!!.attempt))
            controller.invalidateForTestScope(id)
            review.await()
            assertFalse(controller.reviewPlan(old, approved = true))
            val again = reopen(resumed)
            controller.restore(again)
            assertNull(controller.pending.value)
            assertNull(again.record.agentProgress.plan)
            assertNull(again.record.agentProgress.question)
            assertThrows(StudioTaskScopeChanged::class.java) { again.enforceLiveToolScope("write_file", args("{}")) }
            again.enforceLiveToolScope("test_project", args("{}"))
        } finally { review.cancelAndJoin() }
    }

    private fun args(value: String): JsonObject = Json.parseToJsonElement(value).jsonObject

    private fun tool(execution: StudioTaskExecution, name: String) = controller.tools(execution).single { it.name == name }

    private fun execution() = StudioTaskExecution(store(), StudioTaskRecord(scope, "Fix the counter")).apply { start() }

    private fun store() = StudioTaskStore(files.root.resolve("studio-task.json"))
}
