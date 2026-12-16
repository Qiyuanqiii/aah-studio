package dev.aah.lab

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 界面只拿别名与指纹：私钥、keystore 原文与两个口令都不进入界面状态。 */
internal data class SigningSummary(val alias: String, val sha256: String)

/** 界面与签名存储之间的唯一接缝；失败语义由存储给出，界面只负责展示。 */
internal interface ReleaseSigningPortal {
    fun identity(): SigningSummary?
    fun importKeyStore(bytes: ByteArray, storePassword: CharArray, alias: String): SigningSummary
    fun clear()
}

internal class StoreReleaseSigning(private val store: ReleaseSigningStore) : ReleaseSigningPortal {
    override fun identity(): SigningSummary? = store.identity()?.summary()

    override fun importKeyStore(
        bytes: ByteArray, storePassword: CharArray, alias: String,
    ): SigningSummary = store.importKeyStore(bytes, storePassword, alias).summary()

    override fun clear() = store.clear()

    private fun SigningIdentity.summary() = SigningSummary(alias, sha256)
}

internal data class ReleaseSigningState(
    val alias: String = "",
    val sha256: String = "",
    val keystoreName: String = "",
    val keystoreBytes: Int = 0,
    val unreadableSaved: Boolean = false,
    val failure: String? = null,
) {
    val imported: Boolean get() = sha256.isNotEmpty()
    val attached: Boolean get() = keystoreName.isNotEmpty()
}

/** 失败各有固定文案：不重试、不回显口令与文件内容，也不依赖存储侧的异常消息。 */
internal fun SigningKeyError.studioImportMessage(): String = when (this) {
    SigningKeyError.UNREADABLE -> "无法解析该文件，请选择 PKCS12 格式的 keystore"
    SigningKeyError.UNSUPPORTED_FORMAT -> "不支持 JKS，请选择 PKCS12 格式的 keystore"
    SigningKeyError.STORE_PASSWORD -> "keystore 密码错误"
    SigningKeyError.KEY_PASSWORD -> "请使用容器和私钥口令一致的 PKCS12"
    SigningKeyError.ALIAS_MISSING -> "keystore 中没有该别名"
    SigningKeyError.NOT_PRIVATE_KEY -> "该别名不含私钥或证书，无法用于签名"
}

internal const val unreadableSourceMessage = "无法读取所选文件，请重新选择不超过 1 MB 的 PKCS12 keystore"
internal const val unreadableSavedMessage = "已保存的签名配置无法读取，请重新导入或清除"

/**
 * 导入表单的状态机。所有口令与 keystore 原文只在本次调用期间存在于内存，
 * 不写日志、不进回执与作品库，也没有任何自动重试。
 */
internal class ReleaseSigningSession(private val portal: ReleaseSigningPortal) {
    var state = ReleaseSigningState()
        private set

    private var pending: ByteArray? = null
    private var closed = false

    fun refresh() {
        val base = state.copy(failure = null, unreadableSaved = false)
        state = try {
            val identity = portal.identity()
            base.copy(alias = identity?.alias.orEmpty(), sha256 = identity?.sha256.orEmpty())
        } catch (_: Exception) {
            // 已保存但读不出时不静默降级成「未导入」：提示并给出清除入口。
            base.copy(alias = "", sha256 = "", unreadableSaved = true, failure = unreadableSavedMessage)
        }
    }

    @Synchronized fun attach(name: String, bytes: ByteArray) {
        if (closed) { bytes.fill(0); return }
        release()
        pending = bytes
        state = state.copy(keystoreName = name, keystoreBytes = bytes.size, failure = null)
    }

    /** 读取所选文件失败：丢弃本次选择，存储未动。 */
    @Synchronized fun sourceUnavailable() {
        if (closed) return
        release()
        state = state.copy(keystoreName = "", keystoreBytes = 0, failure = unreadableSourceMessage)
    }

    fun report(message: String) {
        state = state.copy(failure = message)
    }

    fun importKeyStore(storePassword: CharArray, alias: String) {
        // The picker buffer belongs to the dialog. Disposing it must not destroy an in-flight import.
        val bytes = synchronized(this) { if (closed) null else pending?.copyOf() }
        try {
            if (bytes == null) {
                report("请先选择 keystore 文件")
                return
            }
            val identity = portal.importKeyStore(bytes, storePassword, alias)
            release()
            state = ReleaseSigningState(alias = identity.alias, sha256 = identity.sha256)
        } catch (failure: SigningKeyException) {
            report(failure.error.studioImportMessage())
        } catch (_: Exception) {
            report("导入未完成，已保存的配置未改动")
        } finally {
            storePassword.fill(Char(0))
            bytes?.fill(0)
        }
    }

    fun clear() {
        release()
        state = try {
            portal.clear()
            ReleaseSigningState()
        } catch (_: Exception) {
            state.copy(keystoreName = "", keystoreBytes = 0, failure = "清除未完成，请重试")
        }
    }

    // A lifecycle change can dispose while the picker is reading. Don't keep a late result.
    @Synchronized fun close() {
        closed = true
        release()
    }

    /** 原文用完即清零；仅在本次导入失败后保留供手工重试，不会自动再导入。 */
    @Synchronized private fun release() {
        pending?.fill(0)
        pending = null
    }
}

private const val keystoreLimit = 1 shl 20

private object PickKeystore : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

private fun readKeystore(context: Context, source: Uri): Pair<String, ByteArray> {
    val resolver = context.contentResolver
    val name = SelectedDocument.displayName(resolver, source)
    val input = resolver.openInputStream(source) ?: throw IOException("无法打开所选文件")
    return name to input.use { it.readBounded(keystoreLimit) }
}

private fun InputStream.readBounded(limit: Int): ByteArray {
    val buffer = ByteArray(limit + 1)
    try {
        var total = 0
        while (total < buffer.size) {
            val read = read(buffer, total, buffer.size - total)
            if (read < 0) return buffer.copyOf(total)
            check(read > 0) { "无法读取 keystore" }
            total += read
        }
        throw IOException("keystore 超过上限")
    } finally { buffer.fill(0) }
}

@Composable
internal fun ReleaseSigningDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val session = remember { ReleaseSigningSession(StoreReleaseSigning(ReleaseSigningStore(context))) }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(session.state) }
    var busy by remember { mutableStateOf(false) }
    // 口令只留在本次组合的内存里：不进 rememberSaveable，对话框关闭即丢弃。
    var storePassword by remember { mutableStateOf("") }
    var alias by remember { mutableStateOf("") }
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

    fun show(message: String) {
        session.report(message)
        state = session.state
    }

    DisposableEffect(session) { onDispose { session.close() } }
    LaunchedEffect(session) { work { session.refresh() } }

    val picker = rememberLauncherForActivityResult(PickKeystore) { uri ->
        when {
            uri == null -> Unit
            uri.scheme != ContentResolver.SCHEME_CONTENT -> show("请用系统文件选择器选择本地 keystore")
            else -> scope.launch {
                work {
                    val file = try { readKeystore(context, uri) }
                    catch (stop: CancellationException) { throw stop }
                    catch (_: Exception) { null }
                    if (file == null) session.sourceUnavailable() else session.attach(file.first, file.second)
                }
            }
        }
    }
    val choose: () -> Unit = {
        if (!busy) try {
            // 各家文档提供方对 keystore 的 MIME 类型没有共识。
            picker.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            show("未找到系统文件选择器")
        } catch (_: SecurityException) {
            show("无法访问文件选择器，请检查授权")
        }
    }

    ToolDialogFrame(
        stringResource(R.string.studio_ui_signing_key), StudioSymbol.Key, onDismiss = { if (!busy) onDismiss() },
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
            if (state.imported) {
                Text(stringResource(R.string.studio_ui_sign_imported), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.studio_ui_sign_alias_value, state.alias), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.studio_ui_sign_fingerprint), style = MaterialTheme.typography.labelMedium)
                ToolCodeBlock(state.sha256)
                Text(stringResource(R.string.studio_ui_sign_manual_only), style = MaterialTheme.typography.bodySmall)
            } else if (state.unreadableSaved) {
                Text(stringResource(R.string.studio_ui_sign_unreadable), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            } else {
                Text(stringResource(R.string.studio_ui_sign_not_imported), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.studio_ui_sign_default_key), style = MaterialTheme.typography.bodyMedium)
            }
            HorizontalDivider(color = colors.outlineVariant)
            Text(stringResource(R.string.studio_ui_sign_import_title), Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleSmall)
            StudioButton(onClick = choose, enabled = !busy, shape = fieldShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (state.attached) stringResource(R.string.studio_ui_sign_rechoose) else stringResource(R.string.studio_ui_sign_choose))
            }
            if (state.attached) {
                Text(stringResource(R.string.studio_ui_sign_file_size, state.keystoreName, state.keystoreBytes),
                    style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(storePassword, { storePassword = it }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.studio_ui_sign_password)) }, singleLine = true, enabled = !busy, shape = fieldShape,
                colors = fieldColors, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next))
            OutlinedTextField(alias, { alias = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.studio_ui_sign_alias)) },
                singleLine = true, enabled = !busy, shape = fieldShape, colors = fieldColors,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
            state.failure?.let { ToolNotice(it, error = true) }
            StudioButton(onClick = {
                val store = storePassword.toCharArray()
                val name = alias.trim()
                storePassword = ""
                scope.launch {
                    try { work { session.importKeyStore(store, name) } } finally { store.fill(Char(0)) }
                }
            }, enabled = !busy && state.attached, shape = fieldShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.studio_ui_sign_import_save)) }
            Text(stringResource(R.string.studio_ui_sign_storage_scope),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (state.imported || state.unreadableSaved) {
                TextButton(onClick = { confirmingClear = true }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.studio_ui_sign_clear)) }
            }
        }
    }
    if (confirmingClear) {
        AlertDialog(
            onDismissRequest = { confirmingClear = false },
            title = { Text(stringResource(R.string.studio_ui_sign_confirm_clear)) },
            text = { Text(stringResource(R.string.studio_ui_sign_remove_scope)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmingClear = false
                    scope.launch { work { session.clear() } }
                }) { Text(stringResource(R.string.studio_ui_clear)) }
            },
            dismissButton = { TextButton(onClick = { confirmingClear = false }) { Text(stringResource(R.string.studio_ui_cancel)) } },
        )
    }
}
