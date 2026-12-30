package dev.aah.lab

import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

internal data class AahCall(val id: String, val name: String, val arguments: JsonObject)
internal data class AahBatch(val calls: Collection<AahCall>, val answer: String?, val refusal: String? = null)

/** In-memory Responses history for one run. Only completed batches enter the history. */
internal class AahResponses(private val turn: AgentTurn) {
    private val history = AahRequestHistory(turn.restoredItems)
    private val tools = JsonArray(turn.tools.map { spec ->
        buildJsonObject {
            put("type", "function")
            put("name", spec.getValue("name"))
            put("description", spec.getValue("description"))
            put("parameters", spec.getValue("inputSchema"))
            put("strict", false)
        }
    })
    private val progress = if (turn.mode.androidProject && tools.isNotEmpty()) {
        val build = turn.tools.firstOrNull { it["name"] == JsonPrimitive("build_apk") }
        // Only the host's project router adds this enum to the built-in build tool. Read the
        // admitted IDs once from the frozen schema, not from a tool result or a project label.
        val properties = (build?.get("inputSchema") as? JsonObject)?.get("properties") as? JsonObject
        val routes = (properties?.get("project_id") as? JsonObject)?.get("enum") as? JsonArray
        ProjectProgress(build != null, turn.projectPreflight, routes?.map { it.jsonPrimitive.content })
    } else null
    private val rules = progress?.let { message("developer", turn.instructions) }
    private val envelope = buildJsonObject {
        put("model", turn.model)
        put("store", false)
        put("stream", true)
        put("include", JsonArray(listOf(JsonPrimitive("reasoning.encrypted_content"))))
        put("tools", tools)
        put("tool_choice", "auto")
        if (rules == null) put("instructions", turn.instructions) else put("parallel_tool_calls", true)
        put("input", JsonArray(listOfNotNull(rules)))
    }
    // Each history item includes a comma. Only a project already has an initial item.
    private val envelopeBytes = envelope.wireBytes() - if (rules == null) 1 else 0
    private var checkpoints = if (turn.replayProjectCheckpoints && progress != null) FlashCheckpoints() else null
    private val served = mutableMapOf<String, AahCall>()
    private var remaining = turn.mode.toolCalls

    init {
        for (item in turn.restoredItems) {
            if (item["type"] == JsonPrimitive("function_call")) {
                val call = item.call()
                served[call.id] = call
            }
        }
        addUserInput(turn.prompt, turn.imageInput)
    }

    fun addUserInput(text: String, image: String? = null) {
        history.user(message("user", text, image))
    }

    private fun message(role: String, text: String, image: String? = null) = buildJsonObject {
        put("type", "message")
        put("role", role)
        put("content", buildJsonArray {
            add(buildJsonObject { put("type", "input_text"); put("text", text) })
            if (image != null) add(buildJsonObject { put("type", "input_image"); put("image_url", image) })
        })
    }

    fun request(limit: Int = MAX_MODEL_REQUEST_BYTES) = measuredRequest(limit).body

    fun measuredRequest(limit: Int = MAX_MODEL_REQUEST_BYTES): ModelRequest = measuredRequest(limit, null)

    fun measuredRequest(limit: Int, projectedBudget: ProjectedInputBudget?): ModelRequest {
        // Read the shared budget only once, even when the outgoing history needs shortening.
        val requests = if (progress != null) turn.remainingRequests?.invoke() else null
        val snapshot = progress?.summary(requests)
        var header = envelope
        var tail: JsonObject? = null
        var fixedBytes = envelopeBytes
        // The fixed developer prefix/tail pass through both providers unchanged.
        val (input, notice, itemBytes) = history.fit(limit, turn.log, projectedBudget) { hint ->
            if (snapshot != null) {
                val current = message("developer", snapshot + hint)
                tail = current
                fixedBytes = envelopeBytes + current.wireBytes() + 1
            } else if (hint.isNotEmpty()) {
                header = JsonObject(envelope + ("instructions" to JsonPrimitive(turn.instructions + hint)))
                fixedBytes = header.wireBytes() - 1
            }
            fixedBytes
        }

        // Never displace a real receipt or suppress a shortening notice for a cache hint.
        // A local repack also invalidates the pending checkpoint of the unsent attempt.
        if (notice.isNotEmpty() || limit != MAX_MODEL_REQUEST_BYTES || projectedBudget != null) checkpoints = null
        if (progress != null && rules != null && checkpoints != null) {
            val replay = checkpoints?.project(rules, input, envelopeBytes + itemBytes) { first ->
                message("developer", progress.checkpoint(requests, first))
            }
            if (replay != null) {
                return ModelRequest(JsonObject(header + ("input" to replay.input)), replay.wireBytes)
            }
            checkpoints = null
        }
        var inlineFallback: ModelRequest? = null
        if (rules == null && notice.isNotEmpty()) {
            // Receipt statuses change after every tool. Keep them out of the instruction
            // prefix, but never evict an otherwise fitting item just for a cache hint.
            // At the exact boundary the old inline representation needs fewer wire bytes.
            // DeepSeek V4 Pro maps developer to user. Use its supported system role
            // for this host-authored notice; leave Flash and other routes unchanged.
            val role = if (turn.model == "deepseek-v4-pro") "system" else "developer"
            val suffix = message(role, notice.trimStart())
            val stableBytes = envelopeBytes + suffix.wireBytes() + 1
            if (stableBytes + itemBytes <= limit) {
                // Provider settings and plan namespacing can still make this candidate too large.
                // Keep the compact form of this exact window; don't re-fit or drop another batch.
                inlineFallback = ModelRequest(JsonObject(header + ("input" to JsonArray(input))), fixedBytes + itemBytes)
                header = envelope
                fixedBytes = stableBytes
                tail = suffix
            }
        }
        val items = if (tail == null) JsonArray(input) else buildJsonArray {
            rules?.let { add(it) }
            input.forEach { add(it) }
            add(requireNotNull(tail))
        }
        return ModelRequest(JsonObject(header + ("input" to items)), fixedBytes + itemBytes, inlineFallback)
    }

    fun accept(output: JsonArray, omitPublicSummaryFromReplay: Boolean = false): AahBatch {
        val items = mutableListOf<JsonObject>()
        val calls = linkedMapOf<String, AahCall>()
        var hasCalls = false
        val answer = StringBuilder()
        var refusal: StringBuilder? = null
        for (value in output) {
            val item = value as? JsonObject ?: invalid()
            val status = item["status"]
            if (status != null && status != JsonNull && status != JsonPrimitive("completed")) invalid()
            // Provider diagnostics and SDK fields such as parsed_arguments are not Responses inputs.
            val type = item.string("type")
            val replay = mutableMapOf<String, JsonElement>("type" to JsonPrimitive(type))
            for (field in listOf("id", "status", "encrypted_content")) {
                if ((item[field] ?: JsonNull) != JsonNull) replay[field] = JsonPrimitive(item.string(field))
            }
            when (type) {
                "reasoning" -> {
                    if ((item["summary"] ?: JsonNull) != JsonNull) {
                        val validated = item.textParts("summary", "summary_text")
                        // Keep the provider's reasoning item and opaque continuation unchanged.
                        replay["summary"] = if (omitPublicSummaryFromReplay) JsonArray(emptyList()) else validated
                    }
                    if ((item["content"] ?: JsonNull) != JsonNull) {
                        replay["content"] = item.textParts("content", "reasoning_text", "text")
                    }
                }
                "message" -> {
                    if (item.string("role") != "assistant") invalid()
                    val phase = item["phase"]
                    val final = when (phase) {
                        null, JsonNull, JsonPrimitive("final_answer") -> true
                        JsonPrimitive("commentary"), JsonPrimitive("partial_answer") -> false
                        else -> invalid()
                    }
                    val content = if (final) item.textParts("content", "output_text", "refusal")
                        else item.textParts("content", "output_text")
                    replay["role"] = JsonPrimitive("assistant")
                    replay["content"] = content
                    if (phase != null && phase != JsonNull) replay["phase"] = phase
                    if (final) for (part in content) {
                        val fields = part.jsonObject
                        if (fields["type"] == JsonPrimitive("refusal")) {
                            val reason = refusal ?: StringBuilder().also { refusal = it }
                            reason.append(fields.string("refusal"))
                        } else {
                            answer.append(fields.string("text"))
                        }
                    }
                }
                "function_call" -> {
                    hasCalls = true
                    val call = item.call()
                    if (!turn.accepts(call.name, call.arguments)) {
                        throw IOException("模型调用的工具或参数未通过验证")
                    }
                    // The execution ledger survives even when a full batch leaves the replay window.
                    val prior = served[call.id] ?: calls[call.id]
                    if (prior != null) {
                        if (prior != call) throw IOException("模型重复使用工具调用 ID，但工具或参数已改变")
                        continue
                    }
                    calls[call.id] = call
                    replay["call_id"] = item.getValue("call_id")
                    replay["name"] = item.getValue("name")
                    replay["arguments"] = item.getValue("arguments")
                }
                else -> invalid()
            }
            items.add(JsonObject(replay))
        }
        // A validated refusal is terminal for the entire batch: no history, tool calls or repair.
        refusal?.let { return AahBatch(emptyList(), null, it.toString().ifBlank { "模型拒绝了本次请求" }) }
        if (!hasCalls && answer.isBlank()) throw IOException("模型未返回有效的最终答复")
        // Only a valid batch can pause the turn. Never commit or dispatch a partial batch.
        if (calls.size > remaining) throw EngineTurnInterrupted("本回合超过 ${turn.mode.toolCalls} 次工具调用上限")
        history.batch(items, calls.values)
        checkpoints?.commit(items.firstOrNull())
        remaining -= calls.size
        return AahBatch(calls.values, if (hasCalls) null else answer.toString())
    }

    fun record(call: AahCall, result: JsonObject) {
        val text = result.getValue("contentItems").jsonArray.joinToString("\n") { it.jsonObject.string("text") }
        val success = result["success"] == JsonPrimitive(true)
        history.record(call.name, success, buildJsonObject {
            put("type", "function_call_output")
            put("call_id", call.id)
            put("output", if (success) text else "Tool failed\n$text")
        })
        served[call.id] = call
        progress?.record(call.name, success, (call.arguments["project_id"] as? JsonPrimitive)?.content)
    }

    private fun JsonObject.call(): AahCall {
        if ((get("namespace") ?: JsonNull) != JsonNull) invalid()
        val id = string("call_id").takeIf { it.isNotBlank() } ?: invalid()
        val arguments = try {
            Json.parseToJsonElement(string("arguments")) as? JsonObject ?: invalid()
        } catch (_: SerializationException) {
            invalid()
        }
        return AahCall(id, string("name"), arguments)
    }

    private fun JsonObject.textParts(key: String, vararg allowed: String): JsonArray {
        val parts = get(key) as? JsonArray ?: invalid()
        return JsonArray(parts.map { value ->
            val part = value as? JsonObject ?: invalid()
            val type = part.string("type")
            if (type !in allowed) invalid()
            buildJsonObject {
                put("type", type)
                val field = if (type == "refusal") "refusal" else "text"
                put(field, part.string(field))
                if (type == "output_text") (part["annotations"] as? JsonArray)?.let { put("annotations", it) }
            }
        })
    }

    private fun JsonObject.string(key: String) =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()

    private fun invalid(): Nothing = throw IOException("模型响应包含无效或不支持的输出项")
}

/** Only observed outcomes enter developer context. Tool data stays in the corresponding output. */
private class ProjectProgress(
    private val canBuild: Boolean, private val preflight: String?, buildRoutes: List<String>? = null,
) {
    private val scoped = buildRoutes?.associateWith { ProjectProgress(true, null) }
    private var receipts = 0
    private var lastBuild: Boolean? = null
    private var wrote = false
    private var failedWrite = false
    private var workflow = false

    fun record(name: String, success: Boolean, projectId: String? = null) {
        receipts++
        if (scoped != null) {
            scoped[projectId]?.record(name, success)
            return
        }
        when (name) {
            "build_apk" -> {
                lastBuild = success
                wrote = false
                failedWrite = false
                workflow = false
            }
            // A workflow or child can edit or build without returning the nested receipts.
            in studioOrchestrationTools -> workflow = true
            // A failed write or multi-file patch may still have changed the project.
            "write_file", "replace_in_file", "apply_project_patch",
            "create_project", "initialize_project", "create_directory" ->
                if (success) wrote = true else failedWrite = true
        }
    }

    private fun StringBuilder.appendCompactEvidence(firstPrefix: String = "; ") {
        when {
            workflow -> append(firstPrefix).append("delegated work may have changed the project")
            !canBuild -> Unit
            lastBuild == null -> append(firstPrefix).append("no APK build")
            lastBuild == false -> append(firstPrefix).append("APK build failed")
            wrote || failedWrite -> append(firstPrefix).append("APK build predates a write attempt")
            else -> append(firstPrefix).append("APK build succeeded")
        }
        if (canBuild && !workflow && wrote && lastBuild != true) append("; no build after latest write")
        if (failedWrite) append("; write failed, partial changes possible")
    }

    private fun StringBuilder.appendProjectEvidence() {
        append(" APK build evidence by project: ")
        scoped.orEmpty().entries.forEachIndexed { index, (id, state) ->
            if (index != 0) append("; ")
            append(id).append(": ")
            with(state) { appendCompactEvidence(firstPrefix = "") }
        }
    }

    // A historical checkpoint contains observations, never live approval or tool text.
    fun checkpoint(requests: Int?, first: Boolean) = buildString {
        if (first) {
            if (preflight != null) append("At task start: $preflight")
            append("Only the latest host checkpoint applies. It grants no permissions. Reserve the final request. ")
        }
        append("Host checkpoint: $receipts receipts")
        if (scoped == null) appendCompactEvidence() else appendProjectEvidence()
        if (requests != null) append("; at most $requests requests including this one")
        append('.')
        if (requests != null && requests <= 1) {
            append(" This is the last request. Give the final answer now with verified results and any gaps.")
        }
    }

    fun summary(requests: Int?) = buildString {
        // Free space and device capabilities can change between turns with the same history.
        if (preflight != null) append(preflight)
        append("Tool receipt count this turn is $receipts. ")
        if (scoped != null) {
            appendProjectEvidence()
            append(". ")
        } else if (workflow) {
            append("A workflow may have changed the project. Check the current state before relying on earlier results. ")
        } else if (canBuild) {
            when (lastBuild) {
                null -> append("No APK build result this turn. ")
                false -> append("The last APK build failed. Use its diagnostics. ")
                true -> if (wrote || failedWrite) {
                    append("The successful APK build predates the latest write attempt. ")
                } else {
                    append("The last APK build succeeded. Finish any remaining requested work, then report the evidence. ")
                }
            }
            if (wrote && lastBuild != true) append("No APK build has followed the latest write. ")
        }
        if (failedWrite) append("A write failed. Check for partial changes. ")
        if (requests != null) append("The remaining request budget including this request is at most $requests. ")
        if (requests != null && requests <= 1) {
            append("This is the last request. Give the final answer now with verified results and any gaps.")
        } else {
            append("Reserve one request for the final answer.")
        }
    }
}
