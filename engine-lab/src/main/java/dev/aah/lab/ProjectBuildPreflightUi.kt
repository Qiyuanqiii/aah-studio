package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

@Composable
internal fun rememberBuildPreflightAction(
    project: ProjectSession, worker: GradleWorkerClient, report: (String) -> Unit,
): () -> Unit {
    val context = LocalContext.current.applicationContext
    val target = project.uri
    var open by remember(target) { mutableStateOf(false) }
    if (open && target != null) key(target) {
        var attempt by remember { mutableIntStateOf(0) }
        var result by remember(attempt) { mutableStateOf<ProjectBuildPreflight?>(null) }
        LaunchedEffect(attempt) {
            val check = try {
                runInterruptible(Dispatchers.IO) {
                    AndroidProjectTree(context, target).apply { checkAccess() }.buildPreflight { worker }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ProjectBuildPreflight("未能读取工程", "请检查目录授权，重新打开此工程后再试。")
            }
            if (project.uri == target) result = check
        }
        ProjectBuildPreflightDialog(project.name, result, retry = { attempt++ }, close = { open = false }) {
            if (project.uri == target) try {
                worker.openSetup()
            } catch (_: RuntimeException) {
                report("无法打开构建器，请检查安装与签名后重试")
                open = false
            }
        }
    }
    return {
        if (target != null && project.uri == target) open = true else report("请先打开工程")
    }
}

@Composable
internal fun ProjectBuildPreflightDialog(
    project: String, result: ProjectBuildPreflight?, retry: () -> Unit, close: () -> Unit, openSetup: () -> Unit,
) {
    ToolDialogFrame("构建预检", StudioSymbol.Check, close) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(project.ifBlank { "当前工程" }, style = MaterialTheme.typography.titleMedium)
            Text("只读检查，不调用模型，不执行构建。仅与本机同签名构建器核对状态和依赖摘要。", style = MaterialTheme.typography.bodyMedium)
            if (result == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在核对本机构建环境…")
            } else {
                ToolNotice(result.title, error = result.blocked)
                Text(result.nextStep)
                result.unindexed.take(5).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (result.unindexed.size > 5) Text("另有 ${result.unindexed.size - 5} 项未列出")
                if (result.showSetup) StudioButton(onClick = openSetup) { Text("打开构建器导入依赖") }
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = close) { Text("关闭") }
            StudioButton(onClick = retry, enabled = result != null) { Text("重新检查") }
        }
    }
}
