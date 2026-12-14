package dev.aah.lab

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

private data class TablePage(val count: String, val data: JsonObject)

@Composable
internal fun DatabasePreview(uri: Uri, close: () -> Unit) = key(uri) {
    val context = LocalContext.current
    val requests = remember { Channel<Pair<String, Int>>(Channel.CONFLATED) }
    val list = rememberLazyListState()
    var revision by remember { mutableIntStateOf(0) }
    var tables by remember { mutableStateOf(emptyList<String>()) }
    var partialList by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    var offsets by remember { mutableStateOf(listOf(0)) }
    var page by remember { mutableStateOf<TablePage?>(null) }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(uri, revision) {
        var openReader: SelectedSqlite? = null
        try {
            val reader = runInterruptible(Dispatchers.IO) { SelectedSqlite(context, uri).also { openReader = it } }
            val catalog = runInterruptible(Dispatchers.IO) { Json.parseToJsonElement(reader.listDatabaseTables()).jsonObject }
            tables = catalog.getValue("tables").jsonArray.map { it.jsonPrimitive.content }
            partialList = catalog.getValue("truncated").jsonPrimitive.boolean
            loading = false
            for ((table, offset) in requests) {
                try {
                    page = runInterruptible(Dispatchers.IO) {
                        TablePage(reader.countDatabaseRows(table),
                            Json.parseToJsonElement(reader.readDatabaseRows(table, offset)).jsonObject)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    error = failure.message ?: "无法读取数据表"
                } finally { loading = false }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = failure.message ?: "无法打开数据库"
            loading = false
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { openReader?.close() }
        }
    }

    fun show(table: String, starts: List<Int>) {
        if (loading) return
        loading = true
        error = ""
        page = null
        selected = table
        offsets = starts
        requests.trySend(table to starts.last())
    }
    fun back() {
        if (selected == null) close()
        else if (!loading) {
            selected = null
            page = null
            error = ""
        }
    }
    val table = selected
    ToolDialogFrame(
        if (table == null) "SQLite 数据表" else "数据表预览", StudioSymbol.Database, close,
        onBack = if (table == null) null else ::back, backEnabled = !loading,
        onRequestDismiss = ::back, busy = loading,
    ) {
        if (table != null) Text(table, Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(vertical = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        when {
            error.isNotBlank() -> Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 10.dp)) {
                ToolNotice(error, error = true)
                StudioToolAction(StudioSymbol.Refresh, "重试") {
                    if (table != null) show(table, offsets)
                    else {
                        error = ""
                        loading = true
                        revision++
                    }
                }
            }
            table == null -> LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(vertical = 8.dp)) {
                if (partialList) item {
                    Text("仅列出可预览的部分数据表", style = MaterialTheme.typography.bodySmall)
                } else if (!loading && tables.isEmpty()) item {
                    Text("没有可读取的普通数据表", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(tables, key = { it }) { name ->
                    ToolRow(name, StudioSymbol.Database, onClick = { show(name, listOf(0)) })
                }
            }
            else -> page?.let { result ->
                val next = result.data["nextOffset"]?.jsonPrimitive?.intOrNull
                val offset = offsets.last()
                key(table, offset) {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                        val rows = result.data.getValue("rows").jsonArray
                        Text(
                            if (rows.isEmpty()) "此表没有记录" else "第 ${offset + 1}–${offset + rows.size} 条，共 ${result.count} 条",
                            Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (result.data.getValue("columnsTruncated").jsonPrimitive.boolean) {
                            Text("仅预览部分列", style = MaterialTheme.typography.bodySmall)
                        }
                        TableRows(result.data.getValue("columns").jsonArray, rows)
                    }
                }
                if (offsets.size > 1 || next != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        StudioIconButton(StudioSymbol.Back, "上一页", enabled = offsets.size > 1,
                            onClick = { show(table, offsets.dropLast(1)) })
                        Text("第 ${offsets.size} 页", style = MaterialTheme.typography.labelLarge)
                        StudioIconButton(StudioSymbol.Chevron, "下一页", enabled = next != null,
                            onClick = { if (next != null) show(table, offsets + next) })
                    }
                }
            }
        }
    }
}

@Composable
private fun TableRows(columns: JsonArray, rows: JsonArray) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = (maxWidth / columns.size.coerceAtLeast(1)).coerceIn(132.dp, 300.dp)
        val cell = Modifier.width(width).padding(horizontal = 10.dp, vertical = 8.dp)
        SelectionContainer(Modifier.horizontalScroll(rememberScrollState())) {
            Column {
                Row(Modifier.background(colors.surfaceContainerHigh)) {
                    for (column in columns) Text(column.jsonPrimitive.content, cell.semantics { heading() },
                        style = MaterialTheme.typography.labelLarge)
                }
                for ((index, row) in rows.withIndex()) {
                    Row(if (index % 2 == 1) Modifier.background(colors.surfaceContainerLow) else Modifier) {
                        for (value in row.jsonArray) {
                            val content = when (value) {
                                JsonNull -> "NULL"
                                is JsonObject -> value["blobBytes"]?.let { "二进制 ${it.jsonPrimitive.content} 字节" }
                                    ?: "${value.getValue("text").jsonPrimitive.content}…（已截断）"
                                else -> value.jsonPrimitive.content.ifEmpty { "\"\"" }
                            }
                            Text(content, cell, style = MaterialTheme.typography.bodyMedium,
                                color = if (value is JsonPrimitive && value.isString) colors.onSurface else colors.primary)
                        }
                    }
                }
            }
        }
    }
}
