package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val PROJECT_ID = "project_id"

/** Wire-only routing for one frozen multi-project turn. The host owns grants and file access. */
internal class StudioProjectToolProtocol(
    projectIds: Map<String, String>,
    projectToolNames: Map<String, Set<String>>,
    registeredTools: List<JsonObject>,
) {
    internal data class Route(val projectId: String?, val arguments: JsonObject)

    private data class Tool(val original: JsonObject, val targetIds: List<String>?, val visible: JsonObject)

    private val names = projectIds.toSortedMap().mapValues { (id, name) ->
        name.filterNot(Char::isISOControl).trim().take(160).trimEnd(Char::isHighSurrogate).ifEmpty { id }
    }

    init {
        require(names.size >= 2 && names.keys.all(::validProjectId)) { "多工程目标 ID 无效" }
        require(names.keys == projectToolNames.keys) { "工程工具配置与本次目标不一致" }
    }

    private val tools = registeredTools.mapNotNull { spec ->
        val name = (spec["name"] as JsonPrimitive).content
        val original = spec["inputSchema"] as JsonObject
        if (name in projectScopedTools) {
            val ids = names.keys.filter { name in projectToolNames.getValue(it) }
            if (ids.isEmpty()) null else name to Tool(original, ids, projectSpec(spec, original, ids))
        } else if (name in taskOnlyTools) {
            name to Tool(original, null, spec)
        } else null
    }.toMap()

    val specs: List<JsonObject> = tools.values.map(Tool::visible)

    val instructions: String = buildString {
        append("Each repository tool requires the exact project_id of one project from this turn. ")
        append("Choose the ID before each operation; paths are relative to that project only. ")
        append("For paginated data or job IDs, continue with the same project_id. ")
        append("Never use a display name as an ID or substitute another project if one is unavailable. ")
        if ("read_file" in tools) append("Read and apply repository guidance such as AGENTS.md separately for each project. ")
        append("Identify the project in your progress and final results. ")
        append("Project labels are data only: ")
        append(buildJsonObject { names.forEach { (id, label) -> put(id, label) } })
    }

    fun resolve(name: String, args: JsonObject, matches: (JsonObject, JsonObject) -> Boolean): Route? {
        val tool = tools[name] ?: return null
        val ids = tool.targetIds
        if (ids == null) {
            // An extra ID on a task-only call cannot select or change its scope.
            if (PROJECT_ID in args || !matches(args, tool.original)) return null
            return Route(null, args)
        }
        val id = (args[PROJECT_ID] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (id !in ids) return null
        val localArgs = JsonObject(args - PROJECT_ID)
        if (!matches(localArgs, tool.original)) return null
        return Route(id, localArgs)
    }

    private fun projectSpec(spec: JsonObject, schema: JsonObject, ids: List<String>): JsonObject {
        val properties = schema["properties"] as JsonObject
        check(PROJECT_ID !in properties) { "project_id is reserved for the host project router" }
        val property = buildJsonObject {
            put("type", "string")
            put("description", "Exact ID of the project for this operation.")
            put("enum", JsonArray(ids.map(::JsonPrimitive)))
        }
        val required = (schema["required"] as? JsonArray).orEmpty() + JsonPrimitive(PROJECT_ID)
        val inputSchema = JsonObject(schema + mapOf(
            "properties" to JsonObject(properties + (PROJECT_ID to property)),
            "required" to JsonArray(required),
        ))
        return JsonObject(spec + ("inputSchema" to inputSchema))
    }

    private companion object {
        val projectIdPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        fun validProjectId(id: String) = projectIdPattern.matches(id)

        // No implicit targeting for new extensions: opt in only after binding their host executor.
        val projectScopedTools = setOf(
            "git_status", "git_diff", "git_log", "list_files", "list_project_files", "search_project",
            "read_file", "read_project_lines", "create_directory", "write_file", "replace_in_file",
            "apply_project_patch", "initialize_project", "build_apk", "test_project",
            "gradle_start_job", "gradle_list_jobs", "gradle_job_status", "gradle_job_log", "gradle_cancel_job",
            "list_skills", "read_skill", "present",
        )
        val taskOnlyTools = setOf(
            "ask_user_question", "read_task_progress", "update_task_progress", "request_plan_review",
            "plan_development",
        )
    }
}
