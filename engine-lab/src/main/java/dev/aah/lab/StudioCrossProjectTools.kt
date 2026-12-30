package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class CrossProjectTarget(
    val root: StudioProjectRoot,
    val label: String,
    val wrapper: Boolean,
    val tools: SampleTools,
    val allowed: Set<String>,
    val verify: () -> Unit,
    val fileStamp: (String) -> String?,
)

internal val crossProjectTools = setOf(
    "list_files", "list_project_files", "read_file", "read_project_lines", "search_project",
    "git_status", "git_diff", "git_log", "write_file", "replace_in_file", "apply_project_patch",
    "create_directory", "initialize_project", "build_apk", "test_project",
    "gradle_start_job", "gradle_list_jobs", "gradle_job_status", "gradle_job_log", "gradle_cancel_job",
)

internal val crossProjectMutations = setOf(
    "write_file", "replace_in_file", "apply_project_patch", "create_directory", "initialize_project",
    "gradle_start_job", "gradle_cancel_job",
)

internal fun crossProjectFact(projectId: String, field: String) = "cross:$projectId:$field"

internal fun crossProjectOperationId(
    root: StudioProjectRoot, name: String, args: JsonObject, sourceRevision: String? = null,
    format: StudioReceiptFormat = StudioReceiptFormat.CANONICAL,
): String = studioDigest(root.id + ":" + root.grantGeneration + ":" + sourceRevision.orEmpty() + ":" +
    operationId(name, args, null, format))

/** Keep the existing tool-result envelope while making the selected project unambiguous to either engine. */
internal fun crossProjectEnvelope(projectId: String, label: String, result: JsonObject): JsonObject {
    val content = (result["contentItems"] as? JsonArray).orEmpty()
    val scoped = JsonArray(content.mapIndexed { index, item ->
        if (index != 0 || item !is JsonObject) item else {
            val text = item.visibleTextField("text")
            if (text == null) item else buildJsonObject {
                item.forEach { key, value -> put(key, value) }
                put("text", ("[$projectId · $label]\n" + text).take(16 * 1024))
            }
        }
    })
    return JsonObject(result - "scopeChanged" + ("contentItems" to scoped))
}


internal fun crossProjectWritePaths(name: String, args: JsonObject): List<String> = when (name) {
    "write_file", "replace_in_file" -> listOfNotNull(args.visibleTextField("path"))
    "apply_project_patch" -> (args["edits"] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonObject)?.visibleTextField("path") }.distinct()
    else -> emptyList()
}

internal fun crossProjectRejected(text: String) = buildJsonObject {
    put("success", false)
    put("contentItems", JsonArray(listOf(buildJsonObject {
        put("type", "inputText")
        put("text", text)
    })))
}


private fun JsonObject.visibleTextField(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun StudioRun.currentCrossProjectTests(projectId: String): String? =
    fact(crossProjectFact(projectId, "tests")).takeIf {
        fact(crossProjectFact(projectId, "testAttempt")) == attempt.toString()
    }

internal fun StudioRun.crossProjectStep(id: String, text: String, dispatched: Boolean = false): StudioRun =
    copy(stepProjectId = id, touchedProjectIds = if (dispatched) touchedProjectIds + id else touchedProjectIds,
        step = text.take(110)).note(text)

internal fun StudioTaskRecord.crossProjectJobIsCurrent(root: StudioProjectRoot, id: String): Boolean {
    val beforeEdit = run?.fact(crossProjectFact(root.id, "lastJobBeforeEdit"))
    return gradleJobs.asReversed().filter { it.belongsTo(root) }
        .takeWhile { it.jobId != beforeEdit }.any { it.jobId == id && it.changeId == changeId }
}

/** A submitted, running or all-skipped Gradle job is not completed verification. */
internal fun checkedCrossProjectGradleTests(
    operation: String, state: String, count: (String) -> Long?,
): String? = if (operation == "test" && state == "succeeded") passedGradleTests(count) else null
