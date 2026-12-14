package dev.aah.lab

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal class StudioExtensionSettings(
    val webEnabled: Boolean = false,
    mcpEndpoint: String = "",
    val mcpToken: String = "",
) {
    val mcpUrl = mcpEndpoint.takeIf { it.isNotBlank() }?.let(::parseMcpEndpoint)
    val mcpEndpoint: String get() = mcpUrl?.toString().orEmpty()

    init {
        require(mcpToken.length <= 4096 && (mcpToken.isEmpty() || mcpUrl != null && bearerToken.matches(mcpToken))) {
            "请输入有效的 MCP Bearer 令牌"
        }
    }

    private companion object {
        val bearerToken = Regex("[A-Za-z0-9._~+/\\-]+=*")
    }
}

private fun parseMcpEndpoint(value: String): HttpUrl {
    val address = value.trim()
    val url = address.takeIf { it.length <= 2048 && it.none(Char::isISOControl) }?.toHttpUrlOrNull()
    require(url != null && url.isHttps &&
        url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
        "MCP 地址须为 HTTPS 端点，令牌请填在独立字段"
    }
    return url
}

internal class StudioExtensionVault(context: Context) {
    private val storage = EncryptedStudioSettings(context, "encrypted_tool_settings", "dev.aah.tool_settings.v1")

    fun load(): StudioExtensionSettings = try {
        storage.load()?.let {
            StudioExtensionSettings(it.getBoolean("web"), it.getString("endpoint"), it.getString("token"))
        } ?: StudioExtensionSettings()
    } catch (_: Exception) {
        throw IOException("无法读取加密工具配置，请重新保存设置")
    }

    fun save(settings: StudioExtensionSettings) {
        try {
            storage.save(JSONObject().apply {
                put("web", settings.webEnabled)
                put("endpoint", settings.mcpEndpoint)
                put("token", settings.mcpToken)
            })
        } catch (_: Exception) {
            throw IOException("无法保存加密工具配置")
        }
    }
}

internal fun ProviderSettings?.supportsStudioWebTools() = this?.responsesUrl?.isOfficialDeepSeek == true

@Composable
internal fun StudioExtensionSettingsDialog(
    current: StudioExtensionSettings,
    provider: ProviderSettings?,
    editable: Boolean,
    onSave: (StudioExtensionSettings) -> Unit,
    onClose: () -> Unit,
    dismissSettings: () -> Unit = onClose,
) {
    val supportsWeb = provider.supportsStudioWebTools()
    var webEnabled by remember(current) { mutableStateOf(current.webEnabled) }
    var endpoint by remember(current) { mutableStateOf(current.mcpEndpoint) }
    val sameEndpoint = current.mcpUrl != null && endpoint.trim().toHttpUrlOrNull() == current.mcpUrl
    var token by remember(current, endpoint.trim()) { mutableStateOf("") }
    var removeToken by remember(current, endpoint.trim()) { mutableStateOf(false) }
    var error by remember(endpoint, token, removeToken, webEnabled) { mutableStateOf("") }
    val hasToken = current.mcpToken.isNotEmpty()
    val retainToken = sameEndpoint && hasToken && !removeToken
    val colors = MaterialTheme.colorScheme
    ToolDialogFrame("联网与 MCP", StudioSymbol.Link, dismissSettings, onBack = onClose, onRequestDismiss = onClose) {
        Column(
            Modifier.align(Alignment.CenterHorizontally).widthIn(max = 600.dp).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(webEnabled && supportsWeb, enabled = editable && supportsWeb,
                        role = Role.Switch, onValueChange = { webEnabled = it }),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("网页搜索与读取", style = MaterialTheme.typography.titleMedium)
                    Text(if (supportsWeb) "DeepSeek 对成功的请求单独计费。" else "保存 DeepSeek 官方模型地址后可用。",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                Switch(webEnabled && supportsWeb, onCheckedChange = null, enabled = editable && supportsWeb)
            }
            HorizontalDivider(color = colors.outlineVariant)
            OutlinedTextField(
                endpoint, { endpoint = it }, Modifier.fillMaxWidth(),
                label = { Text("MCP 端点") }, placeholder = { Text("https://example.com/mcp") },
                enabled = editable, singleLine = true, shape = MaterialTheme.shapes.medium,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            if (endpoint.isNotBlank()) {
                val tokenHint = when {
                    token.isNotBlank() -> null
                    retainToken -> "留空沿用已保存的令牌"
                    removeToken -> "保存后将移除令牌。"
                    hasToken -> "更换端点后不会沿用原令牌。"
                    else -> null
                }
                Column {
                    OutlinedTextField(
                        token, { token = it }, Modifier.fillMaxWidth(), label = { Text("Bearer 令牌（可选）") },
                        supportingText = if (tokenHint == null) null else { { Text(tokenHint) } },
                        enabled = editable, singleLine = true, shape = MaterialTheme.shapes.medium,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    if (editable && sameEndpoint && hasToken && token.isBlank()) {
                        TextButton(onClick = { removeToken = !removeToken }) {
                            Text(if (removeToken) "撤销移除" else "移除令牌", color = if (removeToken) colors.primary else colors.error)
                        }
                    }
                }
            } else if (current.mcpUrl != null) {
                Text(if (hasToken) "保存后将断开 MCP 并移除令牌。" else "保存后将断开 MCP。",
                    color = colors.error, style = MaterialTheme.typography.bodyMedium)
            }
            if (error.isNotEmpty()) ToolNotice(error, error = true)
            if (editable) {
                Button(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = MaterialTheme.shapes.medium, onClick = {
                    try {
                        val secret = if (endpoint.isBlank()) "" else token.trim().ifEmpty { if (retainToken) current.mcpToken else "" }
                        onSave(StudioExtensionSettings(webEnabled, endpoint, secret))
                        token = ""
                    } catch (failure: Exception) {
                        error = failure.message ?: "无法保存工具设置"
                    }
                }) { Text("保存") }
            } else {
                Text("任务结束后可更改联网与 MCP 设置。", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
        }
    }
}
