package dev.aah.lab

import android.content.ClipboardManager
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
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

internal fun parseMcpEndpoint(value: String): HttpUrl {
    val address = value.trim()
    val url = address.takeIf {
        it.length <= 2048 && it.startsWith("https://", ignoreCase = true) &&
            it.substring(8).substringBefore('/').let { authority -> authority.isNotEmpty() && '@' !in authority } &&
            it.none { c -> c.isISOControl() || c.isWhitespace() || c == '\\' || c == '{' || c == '}' }
    }?.toHttpUrlOrNull()
    require(url != null && url.isHttps && url.toString().length <= 2048 &&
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
    mcpHttp: OkHttpClient = studioToolHttp,
) {
    val supportsWeb = provider.supportsStudioWebTools()
    var webEnabled by remember(current) { mutableStateOf(current.webEnabled) }
    var endpoint by remember(current) { mutableStateOf(current.mcpEndpoint) }
    val setup = remember(current) { StudioMcpSetup(current, { endpoint }, { endpoint = it }) }
    DisposableEffect(setup, editable) {
        if (!editable) {
            webEnabled = current.webEnabled
            setup.restore()
        }
        onDispose { setup.cancel() }
    }
    val colors = MaterialTheme.colorScheme
    ToolDialogFrame("联网与 MCP", StudioSymbol.Link, dismissSettings, busy = setup.checking, onBack = onClose, onRequestDismiss = onClose) {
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
            StudioMcpFields(setup, current, editable, webEnabled, onSave, mcpHttp)
        }
    }
}

@Composable
private fun StudioMcpFields(
    setup: StudioMcpSetup,
    current: StudioExtensionSettings,
    editable: Boolean,
    webEnabled: Boolean,
    onSave: (StudioExtensionSettings) -> Unit,
    http: OkHttpClient,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val enabled = editable && !setup.checking
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    if (editable) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                // Read a single text item only on tap. Don't resolve content URIs or run intents.
                val text = try {
                    context.getSystemService(ClipboardManager::class.java)?.primaryClip
                        ?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text
                } catch (_: RuntimeException) { null }
                setup.paste(text)
            }, enabled = enabled) { Text("粘贴 MCP 配置") }
            if (!setup.unchanged) {
                TextButton(onClick = setup::restore, enabled = enabled) { Text("还原") }
            } else if (current.mcpUrl != null) {
                TextButton(onClick = { setup.editEndpoint("") }, enabled = enabled) { Text("断开 MCP", color = colors.error) }
            }
        }
    }
    OutlinedTextField(
        setup.endpoint, setup::editEndpoint, Modifier.fillMaxWidth(),
        label = { Text("MCP 端点") }, placeholder = { Text("https://example.com/mcp") },
        enabled = enabled, singleLine = true, shape = MaterialTheme.shapes.medium,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
    )
    if (setup.endpoint.isNotBlank()) {
        Column {
            OutlinedTextField(
                setup.token, setup::editToken, Modifier.fillMaxWidth(), label = { Text("Bearer 令牌（可选）") },
                enabled = enabled, singleLine = true, shape = MaterialTheme.shapes.medium,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation(),
            )
            if (editable && setup.canRetainToken) {
                TextButton(onClick = setup::toggleRetainToken, enabled = enabled) {
                    Text(if (setup.retainToken) "移除令牌" else "沿用已保存的令牌")
                }
            }
        }
        val target = setup.target
        if (target != null) {
            val auth = when {
                setup.token.isNotBlank() -> "发送新令牌"
                setup.retainToken -> "发送已保存的令牌"
                else -> "不发送令牌"
            }
            Text("目标：$target\n验证时$auth，仅获取工具列表。启用后，每次工具调用都需要确认。",
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        setup.preview?.let { result ->
            val title = if (result.partial) "验证成功 · 部分工具" else "验证成功 · 可用工具"
            val skipped = if (result.skipped == 0) "" else "，跳过 ${result.skipped} 项"
            Text("$title$skipped（由服务提供）", style = MaterialTheme.typography.titleSmall)
            ToolCodeBlock(result.names.joinToString("\n"))
        }
    } else if (current.mcpUrl != null) {
        Text("保存后将断开 MCP 并移除已保存的令牌。", color = colors.error, style = MaterialTheme.typography.bodyMedium)
    } else if (editable) {
        Text("输入 HTTPS 地址，或粘贴单个服务的 JSON 配置（mcpServers / servers）。令牌请单独填写。",
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
    setup.error?.let { ToolNotice(it, error = true) }
    when {
        !editable -> Text("任务结束后可更改联网与 MCP 设置。", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        setup.checking -> OutlinedButton(onClick = setup::cancel, modifier = button) { Text("取消验证") }
        else -> {
            if (setup.endpoint.isNotBlank()) {
                OutlinedButton(onClick = { setup.verify(scope, http) }, modifier = button) {
                    Text(if (setup.preview == null) "验证并预览" else "重新验证")
                }
            }
            if (setup.canSave) {
                Button(onClick = { setup.save(webEnabled, onSave) }, modifier = button, shape = MaterialTheme.shapes.medium) {
                    Text(when {
                        setup.unchanged -> "保存"
                        setup.endpoint.isBlank() -> "保存并断开 MCP"
                        current.mcpUrl != null -> "保存并更新 MCP"
                        else -> "保存并启用 MCP"
                    })
                }
            }
        }
    }
}
