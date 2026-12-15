package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 界面与凭证存储之间的唯一接缝；失败语义由存储给出，界面只负责展示。 */
internal interface GitCredentialsPortal {
    fun configured(): Boolean
    fun save(username: String, token: CharArray)
    fun clear()
}

internal class StoreGitCredentials(private val credentials: ProjectGitCredentials) : GitCredentialsPortal {
    // 读回只为判断是否已配置：令牌数组当场清零，界面永远拿不到密钥材料。
    override fun configured(): Boolean = credentials.load()?.let { it.token.fill(Char(0)); true } ?: false

    override fun save(username: String, token: CharArray) = credentials.save(username, token)

    override fun clear() = credentials.clear()
}

internal data class GitCredentialsState(
    val configured: Boolean = false,
    val unreadableSaved: Boolean = false,
    val failure: String? = null,
)

internal const val gitCredentialsUnreadableMessage = "已保存的推送凭证无法读取，请重新保存或清除"

/**
 * 录入表单的状态机。用户名与令牌只在本次调用期间存在于内存，
 * 不写日志、不进回执与作品库，也没有任何自动重试；界面状态里只有「是否已配置」。
 */
internal class GitCredentialsSession(private val portal: GitCredentialsPortal) {
    var state = GitCredentialsState()
        private set

    fun refresh() {
        val base = state.copy(failure = null, unreadableSaved = false)
        state = try {
            base.copy(configured = portal.configured())
        } catch (_: Exception) {
            // 已保存但读不出时不静默降级成「未配置」：提示并给出清除入口。
            base.copy(unreadableSaved = true, failure = gitCredentialsUnreadableMessage)
        }
    }

    fun save(username: String, token: CharArray) {
        try {
            portal.save(username, token)
            state = GitCredentialsState(configured = true)
        } catch (rejected: IllegalArgumentException) {
            // 存储的校验文案是固定文本，不含任何输入内容。
            state = state.copy(failure = rejected.message ?: "用户名或令牌格式不正确")
        } catch (_: Exception) {
            state = state.copy(failure = "保存未完成，已保存的配置未改动")
        } finally {
            token.fill(Char(0))
        }
    }

    fun clear() {
        state = try {
            portal.clear()
            GitCredentialsState()
        } catch (_: Exception) {
            state.copy(failure = "清除未完成，请重试")
        }
    }
}

@Composable
internal fun GitCredentialsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val session = remember { GitCredentialsSession(StoreGitCredentials(ProjectGitCredentials(context))) }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(session.state) }
    var busy by remember { mutableStateOf(false) }
    // 用户名与令牌只留在本次组合的内存里：不进 rememberSaveable，对话框关闭即丢弃。
    var username by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var confirmingClear by remember { mutableStateOf(false) }

    suspend fun work(block: () -> Unit) {
        busy = true
        try {
            withContext(Dispatchers.IO) { block() }
        } finally {
            busy = false
            state = session.state
        }
    }

    LaunchedEffect(session) { work { session.refresh() } }

    ToolDialogFrame(
        "推送凭证", StudioSymbol.Git, onDismiss = { if (!busy) onDismiss() },
        dismissEnabled = !busy, busy = busy, onRequestDismiss = { if (!busy) onDismiss() },
    ) {
        val colors = MaterialTheme.colorScheme
        val fieldShape = MaterialTheme.shapes.medium
        val fieldColors = OutlinedTextFieldDefaults.colors(
            unfocusedBorderColor = colors.outline,
            unfocusedContainerColor = colors.surfaceContainerLowest,
            focusedContainerColor = colors.surfaceContainerLowest,
        )
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.configured) {
                Text("已配置推送凭证", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                Text("git_push 会用本机保存的用户名与访问令牌，把当前分支推到它已配置的上游。",
                    style = MaterialTheme.typography.bodyMedium)
            } else {
                Text("尚未配置推送凭证", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                Text("未配置时 git_push 会以「尚未保存凭证」失败，不会使用远端地址里内嵌的账号密码。",
                    style = MaterialTheme.typography.bodyMedium)
            }
            HorizontalDivider(color = colors.outlineVariant)
            OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth(), label = { Text("用户名") },
                singleLine = true, enabled = !busy, shape = fieldShape, colors = fieldColors,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
            OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), label = { Text("访问令牌") },
                singleLine = true, enabled = !busy, shape = fieldShape, colors = fieldColors,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done))
            state.failure?.let { ToolNotice(it, error = true) }
            StudioButton(onClick = {
                val name = username.trim()
                val secret = token.toCharArray()
                username = ""
                token = ""
                scope.launch { work { session.save(name, secret) } }
            }, enabled = !busy, shape = fieldShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("保存") }
            Text("用户名与令牌只加密保存在本机，不写入日志、构建回执或作品库；保存后界面只显示是否已配置。保存失败不会自动重试。",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (state.configured || state.unreadableSaved) {
                TextButton(onClick = { confirmingClear = true }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("清除已保存的凭证") }
            }
        }
    }
    if (confirmingClear) {
        AlertDialog(
            onDismissRequest = { confirmingClear = false },
            title = { Text("清除已保存的推送凭证？") },
            text = { Text("将删除本机保存的用户名与访问令牌，之后的 git_push 会以「尚未保存凭证」失败。已推送的提交不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmingClear = false
                    scope.launch { work { session.clear() } }
                }) { Text("清除") }
            },
            dismissButton = { TextButton(onClick = { confirmingClear = false }) { Text("取消") } },
        )
    }
}
