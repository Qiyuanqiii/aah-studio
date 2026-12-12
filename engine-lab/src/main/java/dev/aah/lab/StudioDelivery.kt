package dev.aah.lab

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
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
    val tests = delivery["tests"] as? JsonObject
    val buildTests = (delivery["build_tests"] as? JsonPrimitive)?.contentOrNull
    val files = (delivery["files"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    val changes = (delivery["changed_files"] as? JsonPrimitive)?.intOrNull ?: 0
    ToolDialogFrame(title, StudioSymbol.Build, onClose) {
        LazyColumn(Modifier.weight(1f)) {
            if (apk != null) item {
                val name = (apk["package"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val current = artifact != null && artifact.file.name == (apk["name"] as? JsonPrimitive)?.contentOrNull
                val installed = delivery["install"] is JsonObject
                ListItem(headlineContent = { Text("$name-debug.apk", maxLines = 1, overflow = TextOverflow.MiddleEllipsis) },
                    supportingContent = { Text(if (!current) "旧构建 · 产物已变更" else if (installed) "已核验安装" else "已签名") },
                    modifier = Modifier.clickable(enabled = current, onClick = openArtifact))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            if (tests != null) item {
                val count = (tests["tests"] as? JsonPrimitive)?.longOrNull ?: 0
                val failures = (tests["failures"] as? JsonPrimitive)?.longOrNull ?: 0
                val errors = (tests["errors"] as? JsonPrimitive)?.longOrNull ?: 0
                ListItem(headlineContent = { Text("$count 项测试 · ${failures + errors} 失败") }, modifier = Modifier.clickable(onClick = openJobs))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            if (buildTests != null) item {
                ListItem(headlineContent = { Text("构建测试") }, supportingContent = { Text(buildTests) })
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            (delivery["ui"] as? JsonObject)?.let { ui ->
                item {
                    val observed = (ui["observed"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    ListItem(headlineContent = { Text("界面验收通过") }, supportingContent = { Text(observed) })
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            if (changes > 0) item {
                ListItem(headlineContent = { Text("$changes 个改动文件") }, modifier = Modifier.clickable(onClick = openChanges))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            items(files, key = { it }) { path ->
                ListItem(headlineContent = { Text(path, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    modifier = Modifier.clickable { openFile(path) })
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            if (apk == null && tests == null && buildTests == null && changes == 0 && files.isEmpty()) item {
                Text("这次任务没有交付文件", Modifier.padding(vertical = 16.dp))
            }
        }
    }
}
