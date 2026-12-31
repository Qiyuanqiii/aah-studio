package dev.aah.lab

import android.content.ContentResolver
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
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
    val scope = rememberCoroutineScope()
    // Do not put source text in the activity state or silently substitute another block on recreation.
    var pending by remember { mutableStateOf<ReplyBlock?>(null) }
    fun notifyUser(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val requested = pending
        when {
            uri == null -> pending = null
            requested == null || requested != block || uri.scheme != ContentResolver.SCHEME_CONTENT -> {
                pending = null
                notifyUser("保存已中断，请重新选择代码和保存位置")
            }
            else -> scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        requested.writeCodeTo(checkNotNull(context.contentResolver.openOutputStream(uri, "wt")))
                    }
                    notifyUser("已保存代码")
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { notifyUser("代码保存失败，请检查空间或更换保存位置") }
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
            notifyUser("无法打开系统文件选择器")
        }
    }

    if (wide) StudioToolAction(StudioSymbol.Download, "保存代码", pending == null, action = ::save)
    else StudioIconButton(StudioSymbol.Download, "保存代码", enabled = pending == null, onClick = ::save)
}
