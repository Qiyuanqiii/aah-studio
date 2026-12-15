package dev.aah.lab

import io.github.optimumcode.json.schema.JsonSchema
import io.github.optimumcode.json.schema.OutputCollector
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal const val MCP_ARGUMENT_LIMIT_BYTES = 16_000

internal class StudioMcpSchema(val definition: JsonObject) {
    private data class Header(val name: String, val path: List<String>, val type: String)

    private val headers = mutableListOf<Header>()
    private val validator: JsonSchema

    init {
        require(definition.toolString("type") == "object" && definition.toString().length <= 12_000)
        checkStructure(definition, 2_048)
        inspectSchema(definition)
        validator = JsonSchema.fromDefinition(definition.toString())
    }

    fun validate(arguments: JsonObject) {
        checkStructure(arguments, 512)
        require(arguments.toString().toByteArray(Charsets.UTF_8).size <= MCP_ARGUMENT_LIMIT_BYTES) { "MCP 参数超过大小限制" }
        require(validator.validate(arguments, OutputCollector.flag()).valid) { "MCP 参数不符合已列出的输入模式" }
    }

    fun requestHeaders(arguments: JsonObject): Map<String, String> = buildMap {
        for (header in headers) {
            val element = header.path.fold(arguments as JsonElement?) { parent, key -> (parent as? JsonObject)?.get(key) }
                ?: continue
            val primitive = element as JsonPrimitive
            val value = if (header.type == "integer") {
                val integer = primitive.content.toBigDecimal().longValueExact()
                require(integer in -9_007_199_254_740_991L..9_007_199_254_740_991L) { "MCP 整数请求头超出安全范围" }
                integer.toString()
            } else primitive.content
            require(value.length <= 1024) { "MCP 请求头参数过长" }
            put("Mcp-Param-${header.name}", encodeMcpHeader(value))
        }
    }

    private fun inspectSchema(root: JsonObject) {
        var visited = 0
        fun visit(value: JsonElement, depth: Int, propertyPath: List<String>?) {
            require(depth <= 24 && ++visited <= 512)
            if (value is JsonPrimitive && !value.isString && value.booleanOrNull != null) return
            val schema = value as? JsonObject ?: throw IllegalArgumentException("Invalid subschema")
            require(schema.keys.none(unsupported::contains) && schema.toolString("format") != "regex")
            if ("\$schema" in schema) require(schema.toolString("\$schema") in supportedDialects)

            if ("x-mcp-header" in schema) {
                val name = schema.toolString("x-mcp-header")
                val type = schema.toolString("type")
                require(propertyPath != null && propertyPath.isNotEmpty() && name != null && headerName.matches(name) &&
                    type != null && type in headerTypes && headers.size < 8 && headers.none { it.name.equals(name, true) })
                headers += Header(name, propertyPath, type)
            }

            if ("\$ref" in schema) {
                val reference = schema.toolString("\$ref") ?: throw IllegalArgumentException("Invalid local reference")
                visit(resolvePointer(root, reference), depth + 1, null)
            }
            for (keyword in schemaMaps) {
                val contents = schema[keyword] ?: continue
                require(contents is JsonObject)
                for ((key, child) in contents) {
                    val childPath = if (keyword == "properties" && propertyPath != null) propertyPath + key else null
                    visit(child, depth + 1, childPath)
                }
            }
            for (keyword in schemaValues) {
                val child = schema[keyword] ?: continue
                if (keyword == "items" && child is JsonArray) child.forEach { visit(it, depth + 1, null) }
                else visit(child, depth + 1, null)
            }
            for (keyword in schemaLists) {
                val children = schema[keyword] ?: continue
                require(children is JsonArray)
                children.forEach { visit(it, depth + 1, null) }
            }
            if ("dependencies" in schema) {
                val dependencies = schema["dependencies"] as? JsonObject ?: throw IllegalArgumentException("Invalid dependencies")
                dependencies.values.filterNot { it is JsonArray }.forEach { visit(it, depth + 1, null) }
            }
        }
        visit(root, 0, emptyList())
    }

    private fun resolvePointer(root: JsonObject, pointer: String): JsonElement {
        require(pointer.startsWith("#/") && '%' !in pointer)
        return pointer.substring(2).split('/').fold(root as JsonElement) { parent, part ->
            val key = part.replace("~1", "/").replace("~0", "~")
            when (parent) {
                is JsonObject -> parent[key]
                is JsonArray -> key.toIntOrNull()?.let(parent::getOrNull)
                else -> null
            } ?: throw IllegalArgumentException("Unresolved local reference")
        }
    }

    private companion object {
        // The validator uses JVM regexes. Avoid evaluating untrusted patterns or network/recursive schema references.
        val unsupported = setOf("pattern", "patternProperties", "\$dynamicRef", "\$recursiveRef", "\$vocabulary", "\$id")
        val supportedDialects = setOf("http://json-schema.org/draft-07/schema#", "https://json-schema.org/draft/2019-09/schema",
            "https://json-schema.org/draft/2020-12/schema")
        val schemaMaps = listOf("properties", "dependentSchemas", "\$defs", "definitions")
        val schemaValues = listOf("additionalProperties", "unevaluatedProperties", "propertyNames", "items", "additionalItems",
            "unevaluatedItems", "contains", "if", "then", "else", "not")
        val schemaLists = listOf("allOf", "anyOf", "oneOf", "prefixItems")
        val headerTypes = setOf("string", "integer", "boolean")
        val headerName = Regex("[A-Za-z0-9!#$%&'*+.^_`|~\\-]{1,64}")
    }
}

private fun checkStructure(root: JsonElement, maxNodes: Int) {
    var count = 0
    fun visit(value: JsonElement, depth: Int) {
        require(depth <= 24 && ++count <= maxNodes) { "MCP JSON 结构超过限制" }
        when (value) {
            is JsonArray -> value.forEach { visit(it, depth + 1) }
            is JsonObject -> value.values.forEach { visit(it, depth + 1) }
            is JsonPrimitive -> if (value != JsonNull && !value.isString && value.booleanOrNull == null) {
                require(value.content.length <= 128) { "MCP 数值超出范围" }
                val number = value.content.toBigDecimalOrNull()
                require(number != null && number.scale() in -128..128) { "MCP 数值超出范围" }
            }
        }
    }
    visit(root, 0)
}

internal fun encodeMcpHeader(value: String): String {
    val sentinel = value.startsWith("=?base64?") && value.endsWith("?=")
    return if (!sentinel && value == value.trim() && value.none { it != '\t' && it.code !in 0x20..0x7E }) value
    else "=?base64?${Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))}?="
}
