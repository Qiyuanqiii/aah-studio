package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class AgentExtensionTool(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val execute: suspend (JsonObject) -> String,
) {
    init {
        require(name.matches(Regex("[a-z][a-z0-9_]{0,63}"))) { "工具名无效" }
        require(inputSchema["type"] == JsonPrimitive("object")) { "工具参数必须是对象" }
    }

    internal fun spec(): JsonObject = buildJsonObject {
        put("type", "function")
        put("name", name)
        put("description", description)
        put("inputSchema", inputSchema)
    }
}

internal fun extensionTool(
    name: String, description: String, properties: Map<String, JsonObject> = emptyMap(),
    optional: Set<String> = emptySet(), execute: suspend (JsonObject) -> String,
): AgentExtensionTool = AgentExtensionTool(name, description, buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(properties))
    put("required", JsonArray(properties.keys.filterNot(optional::contains).map(::JsonPrimitive)))
    put("additionalProperties", false)
}, execute)

internal fun extensionType(type: String) = buildJsonObject { put("type", type) }

internal fun extensionArray(item: JsonObject, maxItems: Int) = buildJsonObject {
    put("type", "array")
    put("maxItems", maxItems)
    put("items", item)
}
