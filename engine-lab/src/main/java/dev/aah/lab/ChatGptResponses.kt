package dev.aah.lab

import kotlinx.serialization.json.*

private const val PLAN_TOOLS = "aah_studio"
private val planFields = setOf("model", "instructions", "include", "reasoning", "parallel_tool_calls")

/** A separately authorized namespace. A BYOK response can never opt itself in by naming it. */
internal class PlanTools(allowed: Set<String>) : Set<String> by allowed {
    fun localEvent(event: JsonObject): JsonObject = normalizePlanEvent(event)
}

/**
 * Convert only our already supported tools and history to the public SIWC Responses subset.
 * Both engines keep their existing flat local tool names. Never forward hosted tools or billing overrides.
 */
internal fun chatGptRequest(request: JsonObject, model: String, allowed: Set<String>): String {
    require(request.planText("model") == model)
    val names = linkedSetOf<String>()
    val functions = JsonArray(request["tools"]?.jsonArray.orEmpty().mapNotNull { item ->
        val tool = item.jsonObject
        val name = tool.planText("name")
        if (tool.planText("type") != "function" || name == null || name !in allowed) return@mapNotNull null
        require((tool["namespace"] ?: JsonNull) == JsonNull && names.add(name))
        JsonObject(tool.filterKeys { it in setOf("type", "name", "description", "parameters", "strict") })
    })
    val payload = buildJsonObject {
        request.filterKeys { it in planFields }.forEach { (name, value) -> put(name, value) }
        put("store", false)
        put("stream", true)
        put("input", JsonArray(requireNotNull(request["input"]).jsonArray.map { raw ->
            val item = raw.jsonObject
            planInput(item, names)
        }))
        if (functions.isNotEmpty()) put("tools", buildJsonArray {
            add(buildJsonObject {
                put("type", "namespace")
                put("name", PLAN_TOOLS)
                put("description", "AAH Studio local tools for this user task.")
                put("tools", functions)
            })
        })
        when (val choice = request["tool_choice"]) {
            null, JsonNull -> Unit
            is JsonPrimitive -> {
                require(choice.isString && choice.content in setOf("auto", "none", "required"))
                if (functions.isNotEmpty()) put("tool_choice", choice) else require(choice.content != "required")
            }
            is JsonObject -> {
                require(choice.planText("type") == "function" && choice.planText("name") in names &&
                    (choice["namespace"] ?: JsonNull) == JsonNull)
                put("tool_choice", JsonObject(choice + ("namespace" to JsonPrimitive(PLAN_TOOLS))))
            }
            else -> throw IllegalArgumentException()
        }
    }
    return payload.toString()
}

private fun planInput(item: JsonObject, names: Set<String>): JsonObject =
    when (item.planText("type")) {
        "function_call" -> {
            require(item.planText("name") in names && (item["namespace"] ?: JsonNull) == JsonNull)
            JsonObject(item + ("namespace" to JsonPrimitive(PLAN_TOOLS)))
        }
        "function_call_output", "reasoning" -> item
        "message", null -> {
            require(item.planText("role") in setOf("developer", "user", "assistant", "system"))
            if (item.planText("role") == "system") JsonObject(item + ("role" to JsonPrimitive("developer"))) else item
        }
        else -> throw IllegalArgumentException()
    }

// Only transformed items need remeasuring on a local repack. In particular, leave large
// unchanged user text, images and receipts alone. Reuse the actual wire conversion so
// that replacing an existing JSON null is not mistaken for inserting a new field.
internal fun planInputDelta(item: JsonObject, allowed: Set<String>): Int {
    val projected = planInput(item, allowed)
    return if (projected === item) 0 else projected.wireBytes() - item.wireBytes()
}

private fun normalizePlanEvent(event: JsonObject): JsonObject {
    fun item(value: JsonElement): JsonObject {
        val item = value as? JsonObject ?: throw ResponsesStreamException(ResponsesStreamIssue.INVALID_JSON)
        if (item.planText("type") != "function_call") return item
        if (item.planText("namespace") != PLAN_TOOLS)
            throw ResponsesStreamException(ResponsesStreamIssue.UNAUTHORIZED_TOOL)
        return JsonObject(item - "namespace")
    }
    val response = event["response"] as? JsonObject
    if (event.planText("type") in setOf("response.failed", "error")) {
        val code = ((response?.get("error") ?: event["error"]) as? JsonObject)?.planText("code")
            ?: event.planText("code")
        throw PlanFailure(planErrorMessage(null, code), stopTask = code in setOf(
            "subscription_sharing_usage_limit_exceeded", "subscription_sharing_user_not_eligible",
            "subscription_sharing_invalid_user", "chatpass_v2_scope_not_authorized",
            "chatpass_v2_invalid_authorization_context",
        ))
    }
    if (event["item"] != null) return JsonObject(event + ("item" to item(event.getValue("item"))))
    val output = response?.get("output") as? JsonArray ?: return event
    val normalized = JsonObject(response + ("output" to JsonArray(output.map(::item))))
    return JsonObject(event + ("response" to normalized))
}

internal fun parsePlanError(text: String): String? = try {
    val error = Json.parseToJsonElement(text).jsonObject
    (error["error"] as? JsonObject)?.planText("code") ?: error.planText("error")
} catch (_: Exception) { null }

internal fun planErrorMessage(status: Int?, code: String?): String {
    val hint = when (code) {
        "subscription_sharing_usage_limit_exceeded" -> "已达 ChatGPT 方案或应用限额，请在设置中管理用量"
        "subscription_sharing_user_not_eligible" -> "此账户、工作区或策略不允许使用 ChatGPT 方案"
        "subscription_sharing_route_not_supported", "subscription_sharing_unsupported_capability" ->
            "当前 ChatGPT 方案不支持此模型、工具或请求参数"
        "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable" -> "暂时无法查询方案用量或账户，请稍后重试"
        "subscription_sharing_invalid_user" -> "无法确认此 ChatGPT 账户，请重新授权"
        "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context" ->
            "当前 ChatGPT 授权范围不包含此操作，请核对账户权限"
        else -> when (status) {
            401 -> "ChatGPT 授权失效，请重新登录"
            403 -> "ChatGPT 方案受账户权限、地区或策略限制"
            429 -> "请在设置中查看 ChatGPT 用量，或稍后重试"
            503 -> "ChatGPT 方案服务暂不可用，请稍后重试"
            else -> "ChatGPT 方案请求失败，请检查模型与权限"
        }
    }
    return if (status == null) hint else "$hint（HTTP $status）"
}
