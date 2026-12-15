package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ProjectScriptDialog(run: suspend (String, String) -> String, close: () -> Unit) {
    var script by rememberSaveable { mutableStateOf("") }
    var path by rememberSaveable { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    fun execute() {
        if (running || script.isBlank()) return
        running = true
        output = ""
        failure = ""
        scope.launch {
            try {
                output = withContext(Dispatchers.IO) { run(script, path) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failure = error.message ?: "运行脚本失败"
            } finally {
                running = false
            }
            scroll.scrollTo(0)
        }
    }
    ToolDialogFrame("工程脚本", StudioSymbol.Terminal, close, busy = running) {
        val focus = LocalFocusManager.current
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (failure.isNotBlank()) ToolNotice(failure, error = true)
            if (output.isNotEmpty()) {
                val exit = output.substringBefore('\n').removePrefix("exit=").toIntOrNull()
                Text(
                    if (exit == null) "运行输出" else "退出码 $exit",
                    color = if (exit != null && exit != 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                )
                ToolCodeBlock(if (exit == null) output else output.substringAfter('\n'))
            }
            OutlinedTextField(
                script, { script = it }, Modifier.fillMaxWidth(), enabled = !running, minLines = 4, maxLines = 10,
                label = { Text("Bash 脚本") }, shape = MaterialTheme.shapes.medium,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            )
            OutlinedTextField(
                path, { path = it }, Modifier.fillMaxWidth(), enabled = !running, singleLine = true,
                label = { Text("工程内文件路径（可选）") }, shape = MaterialTheme.shapes.medium,
                supportingText = { Text("脚本在临时工作区运行。文件副本可通过标准输入和 /workspace/input 读取。") },
            )
        }
        if (running) {
            OutlinedButton(onClick = close, modifier = Modifier.padding(vertical = 8.dp)) {
                ToolButtonLabel(StudioSymbol.Stop, "停止并关闭")
            }
        } else {
            StudioButton(enabled = script.isNotBlank(), onClick = { focus.clearFocus(); execute() }, shape = MaterialTheme.shapes.medium,
                modifier = Modifier.padding(vertical = 8.dp)) {
                ToolButtonLabel(StudioSymbol.Play, "运行")
            }
        }
    }
}
