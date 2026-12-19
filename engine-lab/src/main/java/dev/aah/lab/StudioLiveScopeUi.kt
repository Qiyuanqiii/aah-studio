package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal const val STUDIO_CHANGE_REQUIREMENTS = "更改任务要求"
internal const val STUDIO_TESTS_ONLY = "只跑测试，不安装"
private const val TESTS_ONLY_EFFECT =
    "检查和测试现有源码（测试可编译），不会自动测试清单里的所有工程。跳过尚未开始的文件修改、打包、安装和界面验收，保留已完成的操作。原有审批照常。"
private const val TESTS_ONLY_WRAPPER_LIMIT =
    "如果工程使用 Gradle Wrapper，只核对已经启动的测试，不新开 Gradle 作业。"
private const val TESTS_ONLY_INSTALL =
    "此前已有安装交接或结果待核对，不会自动撤回。若系统仍在询问是否安装，请在系统界面选择取消。"

@Composable
internal fun StudioTestsOnlyDialog(
    installStarted: Boolean,
    canApply: Boolean,
    onApply: () -> Unit,
    onClose: () -> Unit,
) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(decorFitsSystemWindows = false)) {
        Surface(
            Modifier.safeDrawingPadding().widthIn(max = 560.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        ) {
            StudioPromptBody(content = {
                Text(STUDIO_CHANGE_REQUIREMENTS, Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleLarge)
                StudioTestsOnlyExplanation(installStarted)
                if (!canApply) Text("此任务当前无法更改。不会影响其他任务。",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }, actions = {
                TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") }
                Button(enabled = canApply, onClick = onApply, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(STUDIO_TESTS_ONLY)
                }
            })
        }
    }
}

@Composable
internal fun StudioTestsOnlyAction(onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp)) { Text(STUDIO_TESTS_ONLY) }
}

@Composable
internal fun StudioTestsOnlyExplanation(installStarted: Boolean) {
    Text(TESTS_ONLY_EFFECT, style = MaterialTheme.typography.bodyMedium)
    Text(TESTS_ONLY_WRAPPER_LIMIT, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (installStarted) Text(TESTS_ONLY_INSTALL, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun StudioTestsOnlyStatus(run: StudioRun?) {
    if (run?.testsOnly != true) return
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text("已更改 · $STUDIO_TESTS_ONLY", style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary)
        if (run.projectInstallStarted) Text(TESTS_ONLY_INSTALL, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
