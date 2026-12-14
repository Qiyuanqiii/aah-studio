package dev.aah.lab

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.OkHttpClient

/** A paste is data, not an instruction to run a process, resolve a variable or contact a host. */
internal fun importMcpEndpoint(text: CharSequence?): String {
    require(text != null && text.isNotEmpty()) { "请先复制 HTTPS 端点或单个 MCP 服务的 JSON 配置" }
    require(text.length <= 8192) { "MCP 配置过长，请只复制一个服务的地址" }
    val source = text.toString().trim().removePrefix("\uFEFF").trim()
    if (!source.startsWith("{")) return parseMcpEndpoint(source).toString()

    val root = try {
        parseStudioJsonObject(source)
    } catch (_: StudioExtensionToolException) {
        throw IllegalArgumentException("MCP 配置格式有误，请复制完整的 JSON 对象")
    }
    val wrapper = root.keys.singleOrNull()?.takeIf { it == "mcpServers" || it == "servers" }
    val server = if (wrapper == null) root else {
        val entry = (root[wrapper] as? JsonObject)?.entries?.singleOrNull()
        require(entry != null && entry.key.isNotBlank() && entry.value is JsonObject) {
            "一次只能接入一个 MCP 服务，请单独复制其中一项"
        }
        entry.value as JsonObject
    }
    require(server.keys.all { it == "type" || it == "url" } &&
        ("type" !in server || server.toolString("type") in setOf("http", "streamable-http"))) {
        "仅支持 HTTPS 服务的 type 和 url，不导入命令、请求头或密钥"
    }
    val url = requireNotNull(server.toolString("url")) { "请提供 MCP 服务的 HTTPS 地址（url）" }
    // The JSON tree keeps the last value of a repeated key. Count the original object members
    // so an ambiguous paste can't silently pick a destination, even for escaped key names.
    val expected = server.size + if (wrapper == null) 0 else 2
    require(jsonMemberCount(source) == expected) { "MCP 配置中有重复字段，请只保留一个地址" }
    return parseMcpEndpoint(url).toString()
}

private fun jsonMemberCount(source: String): Int {
    var quoted = false
    var escaped = false
    var count = 0
    for (char in source) {
        when {
            escaped -> escaped = false
            quoted && char == '\\' -> escaped = true
            char == '"' -> quoted = !quoted
            !quoted && char == ':' -> count++
        }
    }
    return count
}

internal data class StudioMcpPreview(val names: List<String>, val partial: Boolean, val skipped: Int)

/** Disposable discovery session. Never use the model provider, run a tool or persist a server cursor. */
internal suspend fun previewMcpTools(settings: StudioExtensionSettings, http: OkHttpClient): StudioMcpPreview =
    withContext(Dispatchers.IO) {
        val client = StudioMcpClient(requireNotNull(settings.mcpUrl), settings.mcpToken, http)
        try {
            withTimeoutOrNull(15_000) {
                val names = linkedSetOf<String>()
                var cursor: String? = null
                var pages = 0
                var skipped = 0
                var truncated: Boolean
                do {
                    val page = parseStudioJsonObject(client.listTools(cursor))
                    val tools = page.getValue("tools") as JsonArray
                    for (tool in tools) names += (tool as JsonObject).requiredToolString("name")
                    skipped += (page["skipped"] as? JsonPrimitive)?.intOrNull ?: 0
                    cursor = page.toolString("next_cursor")
                    truncated = page["truncated"] == JsonPrimitive(true)
                    pages++
                } while (cursor != null && pages < 3 && names.size < 8)
                if (names.isEmpty()) throw StudioExtensionToolException("预览中没有可用工具，请核对地址、权限和工具参数模式")
                StudioMcpPreview(names.take(8), cursor != null || truncated || names.size > 8, skipped)
            } ?: throw StudioExtensionToolException("MCP 验证超时，请检查网络后重试")
        } finally {
            client.close()
        }
    }
