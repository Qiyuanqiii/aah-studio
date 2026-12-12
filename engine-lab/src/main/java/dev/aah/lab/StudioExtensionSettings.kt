package dev.aah.lab

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
) {
    val supportsWeb = provider.supportsStudioWebTools()
    var webEnabled by remember(current) { mutableStateOf(current.webEnabled) }
    var endpoint by remember(current) { mutableStateOf(current.mcpEndpoint) }
    var token by remember(current) { mutableStateOf("") }
    var removeToken by remember(current) { mutableStateOf(false) }
    var error by remember(current) { mutableStateOf("") }
    val sameEndpoint = current.mcpUrl != null && endpoint.trim().toHttpUrlOrNull() == current.mcpUrl
    val retainToken = sameEndpoint && current.mcpToken.isNotEmpty() && !removeToken
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("联网与工具") },
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surface,
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth().toggleable(webEnabled && supportsWeb, enabled = editable && supportsWeb,
                        role = Role.Switch, onValueChange = { webEnabled = it }),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("DeepSeek 网页搜索与读取", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (supportsWeb) "成功的请求单独计费。" else "使用 DeepSeek 官方模型地址时可用。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(webEnabled && supportsWeb, onCheckedChange = null, enabled = editable && supportsWeb)
                }
                OutlinedTextField(
                    endpoint, { endpoint = it }, Modifier.fillMaxWidth(),
                    label = { Text("MCP 端点") }, placeholder = { Text("https://example.com/mcp") },
                    enabled = editable, singleLine = true, shape = MaterialTheme.shapes.medium,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                if (endpoint.isNotBlank()) {
                    OutlinedTextField(
                        token, { token = it }, Modifier.fillMaxWidth(), label = { Text("Bearer 令牌（可选）") },
                        placeholder = { if (retainToken) Text("留空沿用已保存的令牌") },
                        enabled = editable, singleLine = true, shape = MaterialTheme.shapes.medium,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(),
                    )
                }
                if (retainToken) TextButton(onClick = { removeToken = true }, enabled = editable) { Text("移除令牌") }
                if (error.isNotEmpty()) ToolNotice(error, error = true)
            }
        },
        confirmButton = {
            Button(enabled = editable, onClick = {
                try {
                    val secret = if (endpoint.isBlank()) "" else token.trim().ifEmpty { if (retainToken) current.mcpToken else "" }
                    onSave(StudioExtensionSettings(webEnabled, endpoint, secret))
                } catch (failure: Exception) {
                    error = failure.message ?: "无法保存工具设置"
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(if (editable) "取消" else "关闭") } },
    )
}
