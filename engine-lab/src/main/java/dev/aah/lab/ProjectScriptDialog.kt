package dev.aah.lab

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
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
    var running by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = close,
        icon = { StudioMark(StudioSymbol.Terminal, tint = MaterialTheme.colorScheme.primary) },
        title = { Text("工程脚本") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ToolNotice("脚本在临时工作区运行。所选文件的副本可通过标准输入和 /workspace/input 读取。")
                OutlinedTextField(
                    path, { path = it }, Modifier.fillMaxWidth(), enabled = !running, singleLine = true,
                    label = { Text("工程内文件路径（可选）") },
                )
                OutlinedTextField(
                    script, { script = it }, Modifier.fillMaxWidth(), enabled = !running, minLines = 3,
                    maxLines = 8, label = { Text("Bash 脚本") },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
                AnimatedVisibility(running, enter = fadeIn(), exit = fadeOut()) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (output.isNotEmpty()) {
                    Text("运行输出", style = MaterialTheme.typography.labelLarge)
                    ToolCodeBlock(output)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = close) {
                if (running) ToolButtonLabel(StudioSymbol.Stop, "停止并关闭") else Text("关闭")
            }
        },
        confirmButton = {
            Button(enabled = script.isNotBlank() && !running, onClick = {
                running = true
                output = ""
                scope.launch {
                    try { output = withContext(Dispatchers.IO) { run(script, path) } }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (failure: Exception) { output = failure.message ?: "运行脚本失败" }
                    finally { running = false }
                }
            }) { ToolButtonLabel(StudioSymbol.Play, "运行") }
        },
    )
}
