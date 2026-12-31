package dev.aah.lab

import android.content.ContentResolver
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import java.io.OutputStream
import java.io.OutputStreamWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Fence labels are model output. Never use one directly as a filename, path or extension.
internal fun ReplyBlock.codeFileName(): String {
    val extension = when (val label = codeLanguage()) {
        "Kotlin" -> if (language.lowercase().removePrefix("language-") == "kts") "kts" else "kt"
        "Gradle Kotlin DSL" -> "gradle.kts"
        "ProGuard" -> "pro"
        "Java" -> "java"
        "Python" -> "py"
        "JavaScript" -> "js"
        "TypeScript" -> "ts"
        "Shell", "Bash" -> "sh"
        "Zsh" -> "zsh"
        "C++" -> "cpp"
        "C#" -> "cs"
        "Rust" -> "rs"
        "Markdown" -> "md"
        "JSX", "TSX", "JSON", "SQL", "XML", "HTML", "SVG", "CSS", "YAML",
        "Dart", "C", "Go", "Swift", "Gradle", "Groovy", "TOML", "Properties" -> label.lowercase()
        else -> "txt"
    }
    return "AAH-code.$extension"
}

// Close (and flush) the stream before reporting success. Never export a preview or a single page.
internal fun ReplyBlock.writeCodeTo(output: OutputStream) {
    OutputStreamWriter(output, Charsets.UTF_8.newEncoder()).buffered().use { writer ->
        writer.write(codeText)
    }
}

@Composable
internal fun StudioCodeSaveAction(block: ReplyBlock, wide: Boolean) {
    val context = LocalContext.current
    val resources by rememberUpdatedState(LocalResources.current)
    val scope = rememberCoroutineScope()
    // Do not put source text in the activity state or silently substitute another block on recreation.
    var pending by remember { mutableStateOf<ReplyBlock?>(null) }
    fun notifyUser(@StringRes message: Int) = Toast.makeText(context, resources.getString(message), Toast.LENGTH_SHORT).show()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val requested = pending
        when {
            uri == null -> pending = null
            requested == null || requested != block || uri.scheme != ContentResolver.SCHEME_CONTENT -> {
                pending = null
                notifyUser(R.string.studio_reply_code_save_interrupted)
            }
            else -> scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        requested.writeCodeTo(checkNotNull(context.contentResolver.openOutputStream(uri, "wt")))
                    }
                    notifyUser(R.string.studio_reply_code_saved)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { notifyUser(R.string.studio_reply_code_save_failed) }
                finally { pending = null }
            }
        }
    }

    fun save() {
        if (pending != null) return
        pending = block
        try {
            picker.launch(block.codeFileName())
        } catch (_: RuntimeException) {
            pending = null
            notifyUser(R.string.studio_reply_code_picker_failed)
        }
    }

    val label = stringResource(if (wide) R.string.studio_reply_code_save_short else R.string.studio_reply_code_save)
    if (wide) StudioToolAction(StudioSymbol.Download, label, pending == null, action = ::save)
    else StudioIconButton(StudioSymbol.Download, label, enabled = pending == null, onClick = ::save)
}
