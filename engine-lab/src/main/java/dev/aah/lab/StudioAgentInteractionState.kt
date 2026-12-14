package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal data class StudioAgentTaskProgress(
    val goal: String? = null,
    val todos: List<StudioAgentTodo> = emptyList(),
    val plan: StudioAgentPlan? = null,
    val question: StudioAgentQuestion? = null,
) {
    val isEmpty get() = goal == null && todos.isEmpty() && plan == null && question == null
}

internal enum class StudioAgentTodoStatus { PENDING, IN_PROGRESS, COMPLETED, BLOCKED }

// A saved todo is a checkpoint, not proof that its task is still running.
internal fun StudioTaskStatus.inProgressTodoLabel(): String = when (this) {
    StudioTaskStatus.RUNNING -> "进行中"
    StudioTaskStatus.FAILED, StudioTaskStatus.INTERRUPTED -> "已中断"
    StudioTaskStatus.CANCELLED -> "已取消"
    StudioTaskStatus.COMPLETED -> "未确认"
}

internal data class StudioAgentTodo(val text: String, val status: StudioAgentTodoStatus)

internal sealed interface StudioAgentPendingPrompt {
    val id: String
    val changeId: String
}

internal enum class StudioAgentPlanReview { PENDING, APPROVED, REJECTED }

internal data class StudioAgentPlan(
    override val id: String,
    override val changeId: String,
    val summary: String,
    val steps: List<String>,
    val review: StudioAgentPlanReview = StudioAgentPlanReview.PENDING,
) : StudioAgentPendingPrompt

internal data class StudioAgentChoice(val label: String, val description: String? = null)

internal data class StudioAgentAnswer(val text: String, val choiceIndex: Int? = null)

internal data class StudioAgentQuestion(
    override val id: String,
    override val changeId: String,
    val question: String,
    val choices: List<StudioAgentChoice>,
    val answer: StudioAgentAnswer? = null,
) : StudioAgentPendingPrompt

internal fun StudioAgentTaskProgress.toJson() = buildJsonObject {
    goal?.let { put("goal", it) }
    put("todos", JsonArray(todos.map { todo ->
        buildJsonObject {
            put("text", todo.text)
            put("status", todo.status.name.lowercase())
        }
    }))
    plan?.let { plan ->
        put("plan", buildJsonObject {
            put("id", plan.id)
            put("change_id", plan.changeId)
            put("summary", plan.summary)
            put("steps", JsonArray(plan.steps.map(::JsonPrimitive)))
            put("review", plan.review.name.lowercase())
        })
    }
    question?.let { question ->
        put("question", buildJsonObject {
            put("id", question.id)
            put("change_id", question.changeId)
            put("question", question.question)
            put("choices", JsonArray(question.choices.map { choice ->
                buildJsonObject {
                    put("label", choice.label)
                    choice.description?.let { put("description", it) }
                }
            }))
            question.answer?.let { answer -> put("answer", answer.toJson()) }
        })
    }
}

internal fun StudioAgentAnswer.toJson() = buildJsonObject {
    put("text", text)
    choiceIndex?.let { put("choice_index", it) }
}

internal fun JsonObject.toStudioAgentTaskProgress() = StudioAgentTaskProgress(
    goal = agentString("goal"),
    todos = getValue("todos").jsonArray.map { item ->
        val todo = item.jsonObject
        StudioAgentTodo(todo.requiredAgentString("text"), StudioAgentTodoStatus.valueOf(todo.requiredAgentString("status").uppercase()))
    },
    plan = get("plan")?.jsonObject?.let { plan ->
        StudioAgentPlan(
            id = plan.requiredAgentString("id"),
            changeId = plan.requiredAgentString("change_id"),
            summary = plan.requiredAgentString("summary"),
            steps = plan.getValue("steps").jsonArray.map { it.jsonPrimitive.content },
            review = StudioAgentPlanReview.valueOf(plan.requiredAgentString("review").uppercase()),
        )
    },
    question = get("question")?.jsonObject?.let { question ->
        StudioAgentQuestion(
            id = question.requiredAgentString("id"),
            changeId = question.requiredAgentString("change_id"),
            question = question.requiredAgentString("question"),
            choices = question.getValue("choices").jsonArray.map { item ->
                StudioAgentChoice(item.jsonObject.requiredAgentString("label"), item.jsonObject.agentString("description"))
            },
            answer = question["answer"]?.jsonObject?.let { answer ->
                StudioAgentAnswer(answer.requiredAgentString("text"), answer["choice_index"]?.jsonPrimitive?.intOrNull)
            },
        )
    },
)

internal fun JsonObject.agentString(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.requiredAgentString(key: String): String = requireNotNull(agentString(key)) { "Expected $key text" }
