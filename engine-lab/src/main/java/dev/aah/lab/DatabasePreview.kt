package dev.aah.lab

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

@Composable
internal fun DatabasePreview(uri: Uri, close: () -> Unit) {
    val context = LocalContext.current
    val requests = remember(uri) { Channel<String>(Channel.CONFLATED) }
    var tables by remember(uri) { mutableStateOf(emptyList<String>()) }
    var selected by remember(uri) { mutableStateOf<String?>(null) }
    var result by remember(uri) { mutableStateOf("") }
    var error by remember(uri) { mutableStateOf("") }
    var loading by remember(uri) { mutableStateOf(true) }
    LaunchedEffect(uri) {
        var openReader: SelectedSqlite? = null
        try {
            val reader = runInterruptible(Dispatchers.IO) { SelectedSqlite(context, uri).also { openReader = it } }
            tables = runInterruptible(Dispatchers.IO) { reader.tableNames() }
            loading = false
            for (table in requests) {
                try {
                    result = runInterruptible(Dispatchers.IO) {
                        reader.countDatabaseRows(table) + " 条记录\n\n" + reader.readDatabaseRows(table, 0)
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
    AlertDialog(onDismissRequest = close, title = { Text(selected ?: "数据表") }, text = {
        Column(Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            if (selected == null) {
                if (!loading && tables.isEmpty() && error.isBlank()) Text("没有可读取的普通数据表")
                for (table in tables) TextButton(onClick = {
                    loading = true
                    error = ""
                    result = ""
                    selected = table
                    requests.trySend(table)
                }) { Text(table) }
            } else if (result.isNotBlank()) {
                SelectionContainer { Text(result, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }, dismissButton = {
        if (selected != null) TextButton(enabled = !loading, onClick = {
            selected = null; result = ""; error = ""
        }) { Text("返回表列表") }
    }, confirmButton = { TextButton(onClick = close) { Text("关闭") } })
}
