package dev.aah.lab

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** One settings dialog, never saved in instance state. Only an explicit save writes to the vault. */
internal class StudioMcpSetup(
    private val current: StudioExtensionSettings,
    private val readEndpoint: () -> String,
    private val writeEndpoint: (String) -> Unit,
) {
    val endpoint get() = readEndpoint()
    var token by mutableStateOf("")
        private set
    var retainToken by mutableStateOf(current.mcpToken.isNotEmpty())
        private set
    private class Verified(val address: String, val settings: StudioExtensionSettings, val tools: StudioMcpPreview)
    private var verified by mutableStateOf<Verified?>(null)
    val preview get() = verified?.takeIf { it.address == endpoint }?.tools
    var error by mutableStateOf<String?>(null)
        private set
    private var check by mutableStateOf<Job?>(null)

    val checking get() = check != null
    val unchanged get() = endpoint == current.mcpEndpoint && token.isEmpty() && retainToken == current.mcpToken.isNotEmpty()
    val canRetainToken get() = current.mcpToken.isNotEmpty() && endpoint == current.mcpEndpoint && token.isBlank()
    val canSave get() = !checking && (unchanged || endpoint.isBlank() || preview != null)
    val target get() = try { parseMcpEndpoint(endpoint).toString() } catch (_: IllegalArgumentException) { null }

    fun cancel() {
        check?.cancel()
        check = null
        verified = null
        error = null
    }

    fun editEndpoint(value: String) {
        cancel()
        writeEndpoint(value)
        token = ""
        retainToken = false
    }

    fun paste(text: CharSequence?) {
        try {
            editEndpoint(importMcpEndpoint(text))
        } catch (failure: IllegalArgumentException) {
            cancel()
            error = failure.message
        }
    }

    fun restore() {
        editEndpoint(current.mcpEndpoint)
        retainToken = current.mcpToken.isNotEmpty()
    }

    fun editToken(value: String) {
        cancel()
        token = value
    }

    fun toggleRetainToken() {
        if (!canRetainToken) return
        cancel()
        retainToken = !retainToken
    }

    private fun candidateSettings(): StudioExtensionSettings {
        val secret = token.trim().ifEmpty { if (retainToken && canRetainToken) current.mcpToken else "" }
        return StudioExtensionSettings(mcpEndpoint = endpoint, mcpToken = secret)
    }

    fun verify(scope: CoroutineScope, http: OkHttpClient = studioToolHttp): Job? {
        if (checking || endpoint.isBlank()) return null
        cancel()
        val address = endpoint
        val candidate = try {
            candidateSettings()
        } catch (failure: IllegalArgumentException) {
            error = failure.message
            return null
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = previewMcpTools(candidate, http)
                if (isActive && check === coroutineContext.job && address == endpoint) verified = Verified(address, candidate, result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (isActive && check === coroutineContext.job) {
                    error = (failure as? StudioExtensionToolException)?.message ?: "MCP 验证失败，请核对配置后重试"
                }
            } finally {
                if (check === coroutineContext.job) check = null
            }
        }
        check = job
        if (!job.start()) check = null
        return job
    }

    fun save(webEnabled: Boolean, onSave: (StudioExtensionSettings) -> Unit) = save(StudioWebMode.legacy(webEnabled), onSave)

    fun save(webMode: StudioWebMode, onSave: (StudioExtensionSettings) -> Unit) {
        if (!canSave) return
        try {
            // Use the exact validated destination and credential. A web-only change never needs a network request.
            val active = when {
                unchanged -> current
                endpoint.isBlank() -> StudioExtensionSettings()
                else -> verified?.takeIf { it.address == endpoint }?.settings ?: return
            }
            onSave(StudioExtensionSettings(webMode, active.mcpEndpoint, active.mcpToken))
            cancel()
            token = ""
        } catch (_: Exception) {
            error = "无法保存加密工具配置，请重试"
        }
    }
}
