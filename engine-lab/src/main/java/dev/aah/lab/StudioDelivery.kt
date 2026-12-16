package dev.aah.lab

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

@Composable
internal fun StudioDeliveryDialog(
    title: String, delivery: JsonObject, artifact: ProjectApk?,
    openFile: (String) -> Unit, openArtifact: () -> Unit, openChanges: () -> Unit, openJobs: () -> Unit,
    onClose: () -> Unit,
) {
    val apk = delivery["apk"] as? JsonObject
    val ui = delivery["ui"] as? JsonObject
    val tests = delivery["tests"] as? JsonObject
    val buildTests = (delivery["build_tests"] as? JsonPrimitive)?.contentOrNull
    val files = (delivery["files"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        .distinct()
    val changes = (delivery["changed_files"] as? JsonPrimitive)?.intOrNull ?: 0
    ToolDialogFrame(title, StudioSymbol.Build, onClose) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 8.dp)) {
            if (apk != null) item {
                val name = (apk["package"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val current = artifact != null && artifact.file.name == (apk["name"] as? JsonPrimitive)?.contentOrNull
                val installed = delivery["install"] is JsonObject
                ToolRow(
                    label = if (current) checkNotNull(artifact).displayName
                        else if (name.isNotBlank()) "$name.apk" else "APK",
                    symbol = StudioSymbol.Package,
                    supporting = when {
                        !current && installed -> "历史构建，曾核验安装"
                        !current -> "历史构建"
                        installed -> "已核验安装"
                        else -> "已签名"
                    },
                    onClick = if (current) openArtifact else null,
                )
            }
            if (changes > 0) item {
                ToolRow("$changes 项改动", StudioSymbol.Git, openChanges)
            }
            items(files, key = { it }) { path ->
                ToolRow(path.substringAfterLast('/'), StudioSymbol.File, { openFile(path) },
                    supporting = path.substringBeforeLast('/', "").ifBlank { null })
            }
            val hasFiles = apk != null || changes > 0 || files.isNotEmpty()
            val hasChecks = tests != null || buildTests != null || ui != null
            if (hasFiles && hasChecks) item {
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
            }
            if (tests != null) item {
                val count = (tests["tests"] as? JsonPrimitive)?.longOrNull
                val failures = (tests["failures"] as? JsonPrimitive)?.longOrNull ?: 0
                val errors = (tests["errors"] as? JsonPrimitive)?.longOrNull ?: 0
                val skipped = (tests["skipped"] as? JsonPrimitive)?.longOrNull ?: 0
                val state = (tests["state"] as? JsonPrimitive)?.contentOrNull
                val label = when (state) {
                    "failed" -> "测试作业失败"
                    "cancelled" -> "测试作业已取消"
                    "interrupted" -> "测试作业中断"
                    else -> "Gradle 测试"
                }
                ToolRow(label, StudioSymbol.Build, openJobs, supporting = count?.let {
                    "$it 项测试，${failures + errors} 项失败，$skipped 项跳过"
                })
            }
            if (ui != null) item {
                val observed = (ui["observed"] as? JsonPrimitive)?.contentOrNull
                ToolRow("界面验收通过", StudioSymbol.Eye, null, supporting = observed?.takeIf(String::isNotBlank))
            }
            if (buildTests != null) item {
                ToolRow("构建测试", StudioSymbol.Build, null, supporting = buildTests)
            }
            if (!hasFiles && !hasChecks) item {
                Text("此任务暂无交付记录", Modifier.padding(vertical = 16.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
