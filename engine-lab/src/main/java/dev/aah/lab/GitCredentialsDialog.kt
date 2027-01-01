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
    fun repository(): String?
    fun save(repository: String, username: String, token: CharArray)
    fun clear()
}

internal class StoreGitCredentials(private val credentials: ProjectGitCredentials) : GitCredentialsPortal {
    // 读回只为显示已绑定的仓库：令牌数组当场清零，界面永远拿不到密钥材料。
    override fun repository(): String? = credentials.load()?.let { it.token.fill(Char(0)); it.repository }

    override fun save(repository: String, username: String, token: CharArray) = credentials.save(repository, username, token)

    override fun clear() = credentials.clear()
}

internal data class GitCredentialsState(
    val repository: String? = null,
    val unreadableSaved: Boolean = false,
    val failure: String? = null,
) {
    val configured get() = repository != null
}

internal const val gitCredentialsUnreadableMessage = "已保存的推送凭证无法读取，请重新保存或清除"

/**
 * 录入表单的状态机。用户名与令牌只在本次调用期间存在于内存，
 * 不写日志、不进回执与作品库，也没有任何自动重试；界面只保留绑定的仓库地址。
 */
internal class GitCredentialsSession(private val portal: GitCredentialsPortal) {
    var state = GitCredentialsState()
        private set

    fun refresh() {
        val base = state.copy(failure = null, unreadableSaved = false)
        state = try {
            base.copy(repository = portal.repository())
        } catch (_: Exception) {
            // 已保存但读不出时不静默降级成「未配置」：提示并给出清除入口。
            base.copy(unreadableSaved = true, failure = gitCredentialsUnreadableMessage)
        }
    }

    fun save(repository: String, username: String, token: CharArray) {
        try {
            portal.save(repository, username, token)
            state = GitCredentialsState(repository = gitRepositoryUrl(repository.trim()))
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
    var repository by remember { mutableStateOf("") }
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

    LaunchedEffect(session) {
        work { session.refresh() }
        repository = state.repository.orEmpty()
    }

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
            state.repository?.let { saved ->
                Text("已绑定 · $saved", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            }
            OutlinedTextField(repository, { repository = it }, Modifier.fillMaxWidth(),
                label = { Text("HTTPS 仓库地址") }, singleLine = true, enabled = !busy,
                shape = fieldShape, colors = fieldColors,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next))
            OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth(), label = { Text("用户名") },
                singleLine = true, enabled = !busy, shape = fieldShape, colors = fieldColors,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
            OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), label = { Text("访问令牌") },
                singleLine = true, enabled = !busy, shape = fieldShape, colors = fieldColors,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done))
            state.failure?.let { ToolNotice(it, error = true) }
            StudioButton(onClick = {
                val url = repository.trim()
                val name = username.trim()
                val secret = token.toCharArray()
                token = ""
                scope.launch {
                    work { session.save(url, name, secret) }
                    if (state.failure == null) {
                        username = ""
                        repository = state.repository.orEmpty()
                    }
                }
            }, enabled = !busy, shape = fieldShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("保存") }
            Text("凭证加密保存在本机，仅用于这个仓库。推送前会请你确认分支和提交。",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (state.configured || state.unreadableSaved) {
                TextButton(onClick = { confirmingClear = true }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("清除已保存的凭证") }
            }
        }
    }
    if (confirmingClear) {
        StudioAlertDialog(
            onDismissRequest = { confirmingClear = false },
            title = { Text("清除已保存的推送凭证？") },
            text = { Text("将删除本机保存的用户名与访问令牌。已推送的提交不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmingClear = false
                    scope.launch {
                        work { session.clear() }
                        if (state.failure == null) {
                            repository = ""
                            username = ""
                            token = ""
                        }
                    }
                }) { Text("清除") }
            },
            dismissButton = { TextButton(onClick = { confirmingClear = false }) { Text("取消") } },
        )
    }
}
