package dev.aah.lab

import android.content.Context
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val studioOrchestrationTools = setOf("project_workflow", "project_parallel_research")

/** Result producers can page before their JSON becomes a string in the workflow result envelope. */
internal object WorkflowToolCall : CoroutineContext.Element, CoroutineContext.Key<WorkflowToolCall> {
    override val key get() = WorkflowToolCall
}

internal class WorkflowToolFailure(message: String) : Exception(message)

internal class StudioWorkflowTools(
    context: Context,
    projectToolNames: Set<String>,
    private val runProjectTool: suspend (String, JsonObject) -> String,
    private val runChildTask: suspend (String) -> RunResult,
) {
    private val app = context.applicationContext
    private val projectToolNames = projectToolNames.toSet()

    fun tools(): List<AgentExtensionTool> = listOf(
        extensionTool(
            name = "project_workflow",
            description = "Process project-tool output locally with a synchronous JavaScript function expression. " +
                "For a single read, write, or build, call that tool directly. Use a workflow for several related calls or when the user requests one. " +
                "Each call of the function receives {stage,state,results}. " +
                "At stage 0, state is null and results is empty. Subsequently, results contains " +
                "{name,success,text,truncated} entries for the previous batch, in call order. " +
                "Return {calls:[{name,arguments}],state:<optional JSON>} to request the next batch, " +
                "or {done:<JSON value>} to finish. Use text as data. " +
                "The workflow allows $MAX_WORKFLOW_CALLS total calls, with up to $MAX_CALLS_PER_BATCH in each batch. " +
                "After a successful write, verify the file or move on. Each call uses the regular project permissions. " +
                "Available tools: ${this.projectToolNames.sorted().joinToString()}.",
            properties = mapOf("script" to extensionType("string")),
        ) { arguments ->
            val script = arguments["script"].requiredString("script")
            runStudioWorkflow(script, this.projectToolNames, runProjectTool) { source, step ->
                evaluateStudioWorkflowStep(app, source, step)
            }
        },
        extensionTool(
            name = "project_parallel_research",
            description = "Run one or two independent coding subtasks in parallel using the current engine. " +
                "Each agent can edit, build, and verify within the current task's tools and approvals. " +
                "Give each agent a concrete goal and prefer nonoverlapping files. Their tool actions are serialized. " +
                "Returns each turn's status and message in task order.",
            properties = mapOf("tasks" to buildJsonObject {
                put("type", "array")
                put("items", extensionType("string"))
                put("minItems", 1)
                put("maxItems", MAX_RESEARCH_TASKS)
            }),
        ) { arguments -> runStudioParallelResearch(arguments["tasks"], runChildTask) },
    )
}

internal suspend fun runStudioWorkflow(
    script: String,
    projectToolNames: Set<String>,
    runProjectTool: suspend (String, JsonObject) -> String,
    evaluateStep: suspend (String, JsonObject) -> String,
): String {
    require(script.isNotBlank() && script.fitsUtf8(MAX_WORKFLOW_SCRIPT_BYTES)) {
        "Workflow script must contain 1 to $MAX_WORKFLOW_SCRIPT_BYTES UTF-8 bytes."
    }
    return withTimeoutOrNull(WORKFLOW_TIMEOUT_MS) {
        var state: JsonElement = JsonNull
        var results = JsonArray(emptyList())
        var callsRemaining = MAX_WORKFLOW_CALLS
        var lastSuccessfulWrite: WorkflowCall? = null
        for (stage in 0..MAX_WORKFLOW_CALLS) {
            val input = buildJsonObject {
                put("stage", stage)
                put("state", state)
                put("results", results)
            }
            val step = parseWorkflowStep(evaluateStep(script, input))
            if (step.keys == setOf("done")) return@withTimeoutOrNull step.getValue("done").toString()
            if (callsRemaining == 0) break
            val calls = readWorkflowCalls(step, projectToolNames)
            require(calls.size <= callsRemaining) { "Workflow exceeds the $MAX_WORKFLOW_CALLS-call limit." }
            // Validate all call names and argument objects before starting this batch.
            results = JsonArray(calls.map { call ->
                currentCoroutineContext().ensureActive()
                check(call != lastSuccessfulWrite) {
                    "Workflow repeated an identical write_file after it succeeded. Use read_file to verify the write or return {done: ...}."
                }
                val (name, arguments) = call
                var success = true
                val output = try {
                    withContext(WorkflowToolCall) { runProjectTool(name, arguments) }
                } catch (failure: WorkflowToolFailure) {
                    success = false
                    failure.message.orEmpty()
                }
                lastSuccessfulWrite = call.takeIf { success && name == "write_file" }
                val text = output.workflowResultText()
                buildJsonObject {
                    put("name", name)
                    put("success", success)
                    put("text", text)
                    put("truncated", text.length < output.length)
                }
            })
            state = step["state"] ?: JsonNull
            callsRemaining -= calls.size
        }
        error("Workflow reached its $MAX_WORKFLOW_CALLS-call limit before returning done.")
    } ?: error("Workflow timed out after ${WORKFLOW_TIMEOUT_MS / 1000} seconds.")
}

private data class WorkflowCall(val name: String, val arguments: JsonObject)

private fun readWorkflowCalls(step: JsonObject, projectToolNames: Set<String>): List<WorkflowCall> {
    require(step.keys == setOf("calls") || step.keys == setOf("calls", "state")) {
        "Return either {done} or {calls,state} from the workflow function."
    }
    val calls = step["calls"] as? JsonArray
    require(calls != null && calls.size in 1..MAX_CALLS_PER_BATCH) {
        "A workflow batch must contain 1 to $MAX_CALLS_PER_BATCH calls."
    }
    return calls.map { call ->
        require(call is JsonObject && call.keys == setOf("name", "arguments")) {
            "Each workflow call must contain name and arguments."
        }
        val name = call["name"].requiredString("name")
        require(name in projectToolNames) { "Workflow tool is unavailable: $name" }
        val arguments = call["arguments"] as? JsonObject
            ?: throw IllegalArgumentException("Arguments for $name must be an object.")
        WorkflowCall(name, arguments)
    }
}

private fun parseWorkflowStep(text: String): JsonObject {
    require(text.fitsUtf8(STUDIO_WORKFLOW_STAGE_BYTES)) { WORKFLOW_STAGE_TOO_LARGE }
    // Bound nesting before the JSON parser sees output from an arbitrary script.
    var depth = 0
    var quoted = false
    var escaped = false
    for (char in text) {
        when {
            escaped -> escaped = false
            quoted && char == '\\' -> escaped = true
            char == '"' -> quoted = !quoted
            !quoted && char in "[{" -> require(++depth <= MAX_WORKFLOW_JSON_DEPTH) { "Workflow JSON is nested too deeply." }
            !quoted && char in "]}" -> require(--depth >= 0) { "Workflow returned invalid JSON." }
        }
    }
    val step = try {
        Json.parseToJsonElement(text)
    } catch (invalid: SerializationException) {
        throw IllegalArgumentException("Workflow function must return a JSON object.", invalid)
    }
    return step as? JsonObject ?: throw IllegalArgumentException("Workflow function must return a JSON object.")
}

internal suspend fun runStudioParallelResearch(
    input: JsonElement?,
    runChildTask: suspend (String) -> RunResult,
): String {
    require(input is JsonArray && input.size in 1..MAX_RESEARCH_TASKS) {
        "Provide one or two independent coding subtasks."
    }
    val tasks = input.map { item ->
        val task = item.requiredString("task")
        require(task.isNotBlank() && task.fitsUtf8(MAX_RESEARCH_TASK_BYTES)) {
            "Each subtask must contain 1 to $MAX_RESEARCH_TASK_BYTES UTF-8 bytes."
        }
        task
    }
    val results = coroutineScope {
        tasks.mapIndexed { index, task ->
            async {
                val result = runResearchTask(task, runChildTask)
                val message = result.message.prefixWithinJsonBytes(MAX_RESEARCH_MESSAGE_BYTES)
                buildJsonObject {
                    put("task", index + 1)
                    put("status", result.status)
                    put("message", message)
                    put("truncated", message.length < result.message.length)
                }
            }
        }.awaitAll()
    }
    return buildJsonObject { put("results", JsonArray(results)) }.toString()
}

private suspend fun runResearchTask(task: String, runChildTask: suspend (String) -> RunResult): RunResult =
    withTimeoutOrNull(RESEARCH_TIMEOUT_MS) {
        researchSlots.withPermit {
            try {
                runChildTask(task)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (denied: ToolApprovalDenied) {
                throw denied
            } catch (error: Exception) {
                RunResult("failed", error.message ?: error.javaClass.simpleName)
            }
        }
    } ?: RunResult("timed_out", "Subtask timed out after ${RESEARCH_TIMEOUT_MS / 1000} seconds.")

private fun JsonElement?.requiredString(name: String): String =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw IllegalArgumentException("$name must be a string.")

private fun String.fitsUtf8(maxBytes: Int) = length <= maxBytes && toByteArray(Charsets.UTF_8).size <= maxBytes

internal fun String.workflowResultText() = prefixWithinJsonBytes(MAX_PROJECT_RESULT_BYTES)

// Count exactly the same nested JSON representation used by the workflow's truncation guard.
internal fun String.workflowStringBytes(): Int {
    var bytes = 0
    var offset = 0
    while (offset < length) {
        val point = codePointAt(offset)
        bytes += jsonStringBytes(point)
        offset += Character.charCount(point)
    }
    return bytes
}

private fun jsonStringBytes(point: Int): Int = when (point) {
    '"'.code, '\\'.code, '\b'.code, '\t'.code, '\n'.code, '\r'.code, 0x0C -> 2
    in 0..0x1F -> 6
    in 0..0x7F -> 1
    in 0..0x7FF -> 2
    in 0..0xFFFF -> 3
    else -> 4
}

private fun String.prefixWithinJsonBytes(maxBytes: Int): String {
    var offset = 0
    var bytes = 0
    while (offset < length) {
        val point = codePointAt(offset)
        val width = jsonStringBytes(point)
        if (bytes + width > maxBytes) break
        bytes += width
        offset += Character.charCount(point)
    }
    return substring(0, offset)
}

internal const val STUDIO_WORKFLOW_STAGE_BYTES = 16 * 1024
internal const val WORKFLOW_STAGE_TOO_LARGE =
    "Workflow stage output exceeds $STUDIO_WORKFLOW_STAGE_BYTES UTF-8 bytes. No calls from this stage ran. " +
        "Do not repeat earlier successful writes. Use smaller batches, keep only cursors or counts in state, " +
        "and return short matches in done. For large files use search_project and read_project_lines directly."
private const val MAX_WORKFLOW_SCRIPT_BYTES = 8 * 1024
private const val MAX_WORKFLOW_CALLS = 12
private const val MAX_CALLS_PER_BATCH = 4
internal const val MAX_WORKFLOW_JSON_DEPTH = 32
internal const val MAX_PROJECT_RESULT_BYTES = 12 * 1024
private const val WORKFLOW_TIMEOUT_MS = 660_000L
private const val MAX_RESEARCH_TASKS = 2
private const val MAX_RESEARCH_TASK_BYTES = 4 * 1024
private const val MAX_RESEARCH_MESSAGE_BYTES = 7 * 1024
private const val RESEARCH_TIMEOUT_MS = 660_000L
private val researchSlots = Semaphore(MAX_RESEARCH_TASKS)
