package dev.aah.lab

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal const val STUDIO_ASK_USER_QUESTION = "ask_user_question"
internal const val STUDIO_UPDATE_TASK_PROGRESS = "update_task_progress"
internal const val STUDIO_REQUEST_PLAN_REVIEW = "request_plan_review"
internal const val STUDIO_READ_TASK_PROGRESS = "read_task_progress"
internal const val STUDIO_AGENT_ANSWER_LIMIT = 800

internal class StudioAgentInteractionController(private val promptTimeoutMillis: Long = 90_000L) {
    private class Waiting(val prompt: StudioAgentPendingPrompt) {
        val reply = CompletableDeferred<StudioAgentPendingPrompt>()
    }

    private val lock = Any()
    private var waiting: Waiting? = null
    private val prompt = MutableStateFlow<StudioAgentPendingPrompt?>(null)
    val pending = prompt.asStateFlow()

    fun tools(execution: StudioTaskExecution?): List<AgentExtensionTool> {
        if (execution == null) return emptyList()
        return listOf(
            extensionTool(STUDIO_ASK_USER_QUESTION,
                "Ask one question that needs the user's input. Give concrete choices if they help. " +
                    "Use an empty choices array for an open question. The user can always enter their own answer.",
                questionFields) { args ->
                val choices = args.getValue("choices").jsonArray.map { value ->
                    val choice = value.jsonObject
                    StudioAgentChoice(
                        choice.requiredAgentString("label").checkedAgentText("choice label", 72, String::fitsQuestionLimit),
                        choice.agentString("description")?.checkedAgentText("choice description", 180, String::fitsQuestionLimit),
                    )
                }
                require(choices.map { it.label }.distinct().size == choices.size) { "Choice labels must be unique" }
                val question = StudioAgentQuestion(UUID.randomUUID().toString(), execution.record.changeId,
                    args.requiredAgentString("question").checkedAgentText("question", 400, String::fitsQuestionLimit), choices)
                awaitDecision(execution, question)
            },
            extensionTool(STUDIO_UPDATE_TASK_PROGRESS,
                "Save the current goal and replace the todo list. Use pending, in_progress, completed, or blocked for each item.",
                progressFields) { args ->
                val goal = args.requiredAgentString("goal").checkedAgentText("goal", 300)
                val todos = args.getValue("todos").jsonArray.map { value ->
                    val todo = value.jsonObject
                    StudioAgentTodo(todo.requiredAgentString("text").checkedAgentText("todo", 160),
                        StudioAgentTodoStatus.valueOf(todo.requiredAgentString("status").uppercase()))
                }
                execution.updateAgentProgress { it.copy(goal = goal, todos = todos) }
                "Task progress saved."
            },
            extensionTool(STUDIO_REQUEST_PLAN_REVIEW,
                "Present a plan for explicit user approval before carrying it out. Include an ordered list of concrete steps. " +
                    "An approved plan still requires any usual tool approvals.",
                planFields) { args ->
                val plan = StudioAgentPlan(UUID.randomUUID().toString(), execution.record.changeId,
                    args.requiredAgentString("summary").checkedAgentText("plan summary", 300),
                    args.getValue("steps").jsonArray.map { it.jsonPrimitive.content.checkedAgentText("plan step", 220) })
                awaitDecision(execution, plan)
            },
            extensionTool(STUDIO_READ_TASK_PROGRESS,
                "Read the goal, todos, latest plan review, and latest user answer saved in this conversation. " +
                    "The current_change_id identifies this turn.") {
                val record = execution.record
                buildJsonObject {
                    put("current_change_id", record.changeId)
                    put("progress", record.agentProgress.toJson())
                }.toString()
            },
        )
    }

    fun answerQuestion(id: String, choiceIndex: Int?, freeAnswer: String): Boolean = synchronized(lock) {
        val request = waiting ?: return@synchronized false
        val question = request.prompt as? StudioAgentQuestion ?: return@synchronized false
        if (question.id != id) return@synchronized false
        val answer = if (choiceIndex != null) {
            val choice = question.choices.getOrNull(choiceIndex) ?: return@synchronized false
            StudioAgentAnswer(choice.label, choiceIndex)
        } else {
            val clean = studioAgentAnswerText(freeAnswer) ?: return@synchronized false
            StudioAgentAnswer(clean)
        }
        request.reply.complete(question.copy(answer = answer))
    }

    fun reviewPlan(id: String, approved: Boolean): Boolean = synchronized(lock) {
        val request = waiting ?: return@synchronized false
        val plan = request.prompt as? StudioAgentPlan ?: return@synchronized false
        if (plan.id != id) return@synchronized false
        val review = if (approved) StudioAgentPlanReview.APPROVED else StudioAgentPlanReview.REJECTED
        request.reply.complete(plan.copy(review = review))
    }

    fun detach() = synchronized(lock) {
        waiting?.reply?.completeExceptionally(TaskHold(RunPhase.WAITING, "请重新确认提问或计划"))
    }

    fun invalidateForTestScope(changeId: String) = synchronized(lock) {
        waiting?.takeIf { it.prompt.changeId == changeId }?.reply?.completeExceptionally(StudioTaskScopeChanged())
    }

    suspend fun restore(execution: StudioTaskExecution) {
        val record = execution.record
        if (record.run?.testsOnly == true) return
        try {
            val plan = record.agentProgress.plan?.takeIf { it.changeId == record.changeId }
            when (plan?.review) {
                StudioAgentPlanReview.REJECTED -> throw ToolApprovalDenied("用户拒绝了本次计划")
                StudioAgentPlanReview.PENDING -> awaitDecision(execution, plan.copy(id = UUID.randomUUID().toString()))
                else -> Unit
            }
            execution.record.agentProgress.question?.takeIf { it.changeId == record.changeId && it.answer == null }
                ?.let { awaitDecision(execution, it.copy(id = UUID.randomUUID().toString())) }
        } catch (changed: StudioTaskScopeChanged) {
            // The queue invalidated this wait and discarded the decision with the old scope.
            if (execution.record.run?.testsOnly != true) throw changed
        }
    }

    var foreground: () -> Boolean = { true }

    private suspend fun awaitDecision(execution: StudioTaskExecution, item: StudioAgentPendingPrompt): String {
        currentCoroutineContext().ensureActive()
        val request = Waiting(item)
        synchronized(lock) {
            check(waiting == null) { "已有提问或计划正在等待回复" }
            waiting = request
        }
        try {
            savePrompt(execution, item)
            currentCoroutineContext().ensureActive()
            if (execution.record.run != null) execution.checkpoint {
                it.copy(phase = RunPhase.WAITING, step = if (item is StudioAgentQuestion) "等待回答" else "等待计划审阅")
            }
            if (!foreground()) throw TaskHold(RunPhase.WAITING, "请返回会话处理提问或计划")
            prompt.value = item
            val decision = kotlinx.coroutines.withTimeoutOrNull(promptTimeoutMillis) { request.reply.await() }
                ?: throw TaskHold(RunPhase.WAITING, "请重新确认提问或计划")
            if (execution.record.run != null) execution.checkpoint { it.copy(phase = RunPhase.ACTIVE) }
            currentCoroutineContext().ensureActive()
            savePrompt(execution, decision)
            return when (decision) {
                is StudioAgentQuestion -> buildJsonObject {
                    put("status", "answered")
                    put("answer", checkNotNull(decision.answer).toJson())
                }.toString()
                is StudioAgentPlan -> {
                    if (decision.review == StudioAgentPlanReview.REJECTED) throw ToolApprovalDenied("用户拒绝了本次计划")
                    buildJsonObject {
                        put("status", "approved")
                        put("plan_id", decision.id)
                    }.toString()
                }
            }
        } catch (changed: StudioTaskScopeChanged) {
            execution.checkpoint { if (it.phase == RunPhase.WAITING) it.copy(phase = RunPhase.ACTIVE, reason = "") else it }
            throw changed
        } finally {
            synchronized(lock) {
                waiting = null
                prompt.value = null
            }
            request.reply.cancel()
        }
    }

    private fun savePrompt(execution: StudioTaskExecution, item: StudioAgentPendingPrompt) {
        try {
            execution.updateAgentProgress { current ->
                when (item) {
                    is StudioAgentQuestion -> current.copy(question = item)
                    is StudioAgentPlan -> current.copy(plan = item)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (changed: StudioTaskScopeChanged) {
            throw changed
        } catch (failure: Exception) {
            throw ToolApprovalDenied("无法保存计划审核或提问回复").apply { initCause(failure) }
        }
    }
}

// The question schema's maxLength counts Unicode code points, not UTF-16 units.
// Skip scanning large pastes: one code point occupies at most two UTF-16 units.
internal fun String.fitsQuestionLimit(limit: Int): Boolean =
    length <= limit || (length <= 2L * limit && codePointCount(0, length) <= limit)

internal fun studioAgentAnswerText(text: String): String? {
    if (!text.fitsQuestionLimit(STUDIO_AGENT_ANSWER_LIMIT) || text.isBlank() || '\u0000' in text) return null
    return redactTaskText(text).takeIf { it.fitsQuestionLimit(STUDIO_AGENT_ANSWER_LIMIT) }
}

private fun sanitizeAgentText(text: String): String = redactTaskText(text.filterNot {
    (it.isISOControl() && it != '\n' && it != '\t') || Character.getType(it) == Character.FORMAT.toInt()
}).trim()

private fun String.checkedAgentText(
    field: String, limit: Int, fits: String.(Int) -> Boolean = { length <= it },
): String {
    val error = "$field must contain 1 to $limit characters"
    require(fits(limit)) { error }
    return sanitizeAgentText(this).also { require(it.isNotEmpty() && it.fits(limit)) { error } }
}

private fun objectSchema(properties: Map<String, JsonObject>, required: Set<String> = properties.keys) = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(properties))
    put("required", JsonArray(required.map(::JsonPrimitive)))
    put("additionalProperties", false)
}

private fun arraySchema(items: JsonObject, min: Int, max: Int) = buildJsonObject {
    put("type", "array")
    put("items", items)
    put("minItems", min)
    put("maxItems", max)
}

private fun textSchema(limit: Int) = buildJsonObject {
    put("type", "string")
    put("maxLength", limit)
}

private val questionFields = mapOf(
    "question" to textSchema(400),
    "choices" to arraySchema(objectSchema(mapOf("label" to textSchema(72), "description" to textSchema(180)),
        required = setOf("label")), 0, 4),
)

private val progressFields = mapOf(
    "goal" to textSchema(300),
    "todos" to arraySchema(objectSchema(mapOf("text" to textSchema(160), "status" to buildJsonObject {
        put("type", "string")
        put("enum", JsonArray(StudioAgentTodoStatus.entries.map { JsonPrimitive(it.name.lowercase()) }))
    })), 0, 10),
)

private val planFields = mapOf("summary" to textSchema(300), "steps" to arraySchema(textSchema(220), 1, 8))
