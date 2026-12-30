package dev.aah.lab

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

// Keep the bytes across rotation. Only a presence flag survives process death, never a source URI.
internal class StudioSafModel(state: SavedStateHandle) : ViewModel() {
    val draft = StudioSafDraft(
        restored = state.get<Boolean>("attached") == true, discard = StudioProjectAttachment::release,
    ) { state["attached"] = it }

    // The launcher cannot distinguish two requests. Reserve it until the first result arrives,
    // even if the user has already switched to another project in a second window.
    private var picker: StudioSafDraft.Request? = null
    fun reserve(target: String) = if (picker == null) draft.begin(target)?.also { picker = it } else null
    fun takeResult() = picker.also { picker = null }

    private var importJob: Job? = null
    var reading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)

    fun bind(target: String?): Boolean {
        val pending = draft.pending
        val dropped = draft.bind(target)
        if (pending != null && draft.pending == null) stopReading()
        return dropped
    }

    fun cancel(request: StudioSafDraft.Request) {
        if (picker === request) picker = null
        if (draft.pending !== request) return
        draft.cancel(request)
        stopReading()
    }

    private fun stopReading() {
        importJob?.cancel()
        importJob = null
        reading = false
    }

    override fun onCleared() {
        stopReading()
        draft.clear()
    }

    fun read(app: Context, request: StudioSafDraft.Request, source: Uri) {
        if (draft.pending !== request || reading || draft.preview != null) return
        reading = true
        importJob = viewModelScope.launch {
            try {
                val file = runInterruptible(Dispatchers.IO) {
                    StudioProjectAttachment.importFile(app, Uri.parse(request.target), source)
                }
                draft.stage(request, file)
            } catch (cancel: CancellationException) {
                draft.cancel(request)
                throw cancel
            } catch (failure: Exception) {
                if (draft.pending === request) {
                    error = safSelectionFailure(failure)
                    draft.cancel(request)
                }
            } finally {
                if (draft.pending === request || draft.pending == null) {
                    reading = false
                    importJob = null
                }
            }
        }
    }
}

// Some document providers classify UTF-8 SVG source as an image. Never request a visual wildcard.
internal val studioSafMimeTypes = listOf(
    "text/*", "application/json", "application/xml", "application/javascript", "application/yaml",
    "application/zip", "application/x-zip-compressed", "application/octet-stream", "image/svg+xml",
)

private object PickStudioAttachment : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

/** The existing ordinary document picker remains available outside open projects. */
@Composable
internal fun rememberStudioSafPicker(
    model: StudioSafModel,
    target: () -> Uri?,
    projectName: String,
    onAccepted: () -> Unit,
    report: (String) -> Unit,
): () -> Unit {
    val app = LocalContext.current.applicationContext
    val draft = model.draft
    val owner = target()?.toString()
    LaunchedEffect(owner) {
        if (model.bind(owner)) report("已切换目标，已移除本次文本或 ZIP 附件")
    }
    val picker = rememberLauncherForActivityResult(PickStudioAttachment) { uri ->
        val request = model.takeResult()
        when {
            request == null || request !== draft.pending -> if (uri != null) report("临时选择已失效，请重新选择附件")
            uri == null -> model.cancel(request)
            request.target != target()?.toString() || uri.scheme != ContentResolver.SCHEME_CONTENT -> {
                model.cancel(request)
                report("请为当前工程重新选择本地文本或 ZIP")
            }
            else -> model.read(app, request, uri)
        }
    }
    val choose: () -> Unit = {
        val request = target()?.toString()?.let(model::reserve)
        if (request == null) report("请先完成或取消上次选择") else {
            try {
                picker.launch(studioSafMimeTypes.toTypedArray())
            } catch (_: ActivityNotFoundException) {
                model.cancel(request)
                report("未找到系统文件选择器")
            } catch (_: SecurityException) {
                model.cancel(request)
                report("无法访问文件选择器，请检查授权")
            }
        }
    }
    model.error?.let { message ->
        LaunchedEffect(message) { report(message); model.error = null }
    }
    val pending = draft.pending
    if (pending != null && pending.target == owner) {
        val cancel = { model.cancel(pending) }
        if (model.reading) {
            ToolDialogFrame("正在复制附件", StudioSymbol.Files, cancel, busy = true) {
                TextButton(onClick = cancel, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("取消复制")
                }
            }
        } else draft.preview?.let { file ->
            StudioSafDetails(file, projectName, cancel, accept = {
                val current = target()
                if (current != null && file.belongsTo(current) && draft.accept(pending, current.toString())) {
                    onAccepted()
                } else {
                    model.cancel(pending)
                    report("工程已切换，请重新选择附件")
                }
            })
        }
    }
    return choose
}

@Composable
internal fun StudioSafChip(
    file: StudioProjectAttachment?, projectName: String, enabled: Boolean, choose: () -> Unit, remove: () -> Unit,
) {
    var details by remember(file) { mutableStateOf(false) }
    val name = file?.let { if (it.synthesizedName) stringResource(R.string.studio_home_attachment_unnamed) else it.displayName }
    val label = when {
        file == null -> stringResource(R.string.studio_home_saf_expired)
        file.isZip -> stringResource(R.string.studio_home_saf_zip)
        else -> stringResource(R.string.studio_home_saf_text)
    }
    val symbol = if (file == null) StudioSymbol.Warning else if (file.isZip) StudioSymbol.Package else StudioSymbol.File
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.medium, color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Row(Modifier.widthIn(max = 288.dp), verticalAlignment = Alignment.CenterVertically) {
            // In the shortest 320 dp window only the first 48 dp are visible. Keep them actionable.
            TextButton(onClick = { if (file == null) choose() else details = true }, enabled = enabled,
                modifier = Modifier.weight(1f, fill = false).heightIn(min = 48.dp).semantics {
                    if (name != null) stateDescription = name
                },
                contentPadding = PaddingValues(horizontal = 8.dp)) {
                StudioMark(symbol, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            StudioIconButton(StudioSymbol.Close, stringResource(R.string.studio_home_saf_remove), enabled = enabled, onClick = remove)
        }
    }
    if (details && file != null) {
        StudioSafDetails(file, projectName, { details = false },
            replace = { details = false; choose() }, remove = { details = false; remove() })
    }
}

@Composable
private fun StudioSafDetails(
    file: StudioProjectAttachment, projectName: String, dismiss: () -> Unit, accept: (() -> Unit)? = null,
    replace: (() -> Unit)? = null, remove: (() -> Unit)? = null,
) {
    ToolDialogFrame(if (accept != null) "确认附件" else "本次附件", StudioSymbol.Files, dismiss) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (file.synthesizedName) stringResource(R.string.studio_home_attachment_unnamed) else file.displayName,
                style = MaterialTheme.typography.titleMedium)
            val svg = file.displayName.endsWith(".svg", ignoreCase = true)
            val type = when {
                file.isZip -> "ZIP · ${file.entryCount} 项可读文本"
                svg -> "SVG 源码 · UTF-8"
                else -> "UTF-8 文本"
            }
            Text("$type · ${file.byteCount} 字节")
            if (svg || file.isZip) Text("SVG 只按 UTF-8 源码读取，不渲染，也不发送图像。")
            Text("工程：$projectName")
            Text("已复制 · 仅本次 · 只读\n引用：${file.reference}")
            Text("发送时只提供类型、大小、项数和临时引用，不发送原文件名、地址和正文。模型按需使用工具时，可能收到文本或包内文件名、相对路径和所读片段。请确认没有敏感内容。")
            Text("附件不会自动写入工程或 APK。删除源文件不会撤回副本，发送前可移除。")
            if (accept != null) {
                Text("添加后将替换已有文本或 ZIP，保留 SQLite 数据库。")
                StudioButton(onClick = accept, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("确认添加") }
                TextButton(onClick = dismiss, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("取消") }
            }
            if (replace != null) OutlinedButton(onClick = replace,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("更换") }
            if (remove != null) TextButton(onClick = remove,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("移除") }
        }
    }
}
