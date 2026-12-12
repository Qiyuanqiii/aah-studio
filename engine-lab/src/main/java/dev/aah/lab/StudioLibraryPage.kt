package dev.aah.lab

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.*

@Composable
internal fun StudioLibraryPage(queue: StudioQueue, initial: String, close: () -> Unit,
    onProject: (StudioTaskRecord?) -> Unit, onTask: (String) -> Unit) {
    val library = queue.library
    val app = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val records by queue.records.collectAsState()
    var versions by remember { mutableStateOf<List<StudioVersion>>(emptyList()) }
    var selected by rememberSaveable { mutableStateOf(initial) }
    var revision by remember { mutableIntStateOf(0) }
    var search by rememberSaveable { mutableStateOf("") }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun perform(action: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            val result = try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { e.message ?: "操作失败" }
            finally { busy = false }
            if (!result.isNullOrBlank()) snackbar.showSnackbar(result)
        }
    }
    LaunchedEffect(revision, records.firstOrNull()?.phase, records.firstOrNull()?.run?.evidence) {
        try { versions = withContext(Dispatchers.IO) { library.list() } }
        catch (e: Exception) { snackbar.showSnackbar("无法加载作品库 · ${e.message}") }
    }
    val version = versions.find { it.id == selected } ?: versions.find { selected.isNotEmpty() && it.change == selected }
    val works = versions.groupBy { it.project }
    fun back() { if (selected.isEmpty()) close() else selected = "" }

    StudioPageFrame("作品库", ::back, actions = {
        Text(Formatter.formatFileSize(app, versions.sumOf { it.size }), color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(end = 12.dp))
    }) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 760.dp
            val filtered = works.values.filter { group -> group.any {
                it.name.contains(search, true) || it.packageName.contains(search, true) ||
                    it.files.keys.any { path -> path.contains(search, true) }
            } }
            val scroll = rememberLazyListState()
            val current = version ?: filtered.firstOrNull()?.firstOrNull()?.takeIf { wide }
            StudioListDetail(wide, 328.dp, current, "work detail", keyOf = { it.project }, list = {
                Column(Modifier.fillMaxSize()) {
                    OutlinedTextField(search, { search = it; selected = "" }, placeholder = { Text("搜索作品或文件") },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp), singleLine = true,
                        shape = MaterialTheme.shapes.large)
                    if (filtered.isEmpty()) Text(if (search.isEmpty()) "完成构建或交付后，版本会保存在这里。" else "没有匹配的作品",
                        color = colors.onSurfaceVariant, modifier = Modifier.padding(14.dp))
                    LazyColumn(state = scroll) {
                        items(filtered, key = { it.first().project }) { history ->
                            val newest = history.first()
                            val focused = current?.project == newest.project
                            val highlight by animateColorAsState(if (focused) colors.primaryContainer else colors.surface,
                                tween(155), label = "selected project")
                            Surface(selected = focused, onClick = { selected = newest.id },
                                shape = MaterialTheme.shapes.large, color = highlight) {
                                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    StudioMark(if (newest.apkPath == null) StudioSymbol.File else StudioSymbol.Package, tint = colors.primary)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Text(newest.name, maxLines = 2, fontWeight = FontWeight.SemiBold, overflow = TextOverflow.Ellipsis)
                                        Text("${history.size} 个版本 · ${studioTime(newest.date)}", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }) { item ->
                // The outgoing pane keeps its selected version until the slide is finished.
                val history = works[item.project] ?: return@StudioListDetail
                val picked = history.indexOfFirst { it.id == item.id }
                Column(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
                    val icon = remember(item.id) { mutableStateOf<ProjectApk?>(null) }
                    VersionHeading(item, icon.value)
                    StudioChoices(remember(history) {
                        history.mapIndexed { index, entry -> "版本 ${history.size - index}  ${studioTime(entry.date)}" }
                    }, picked) { selected = history[it].id }
                    StudioSwitch(item.id, "work version", order = { id -> history.indexOfFirst { it.id == id } }) { id ->
                        val entry = history.find { it.id == id } ?: return@StudioSwitch
                        val task = records.find { it.changeId == entry.change }
                        VersionPane(entry, history, queue, task, busy,
                            onIcon = { icon.value = it }, deselect = { selected = "" }, perform = ::perform, refresh = { revision++ },
                            onProject = onProject, onTask = onTask)
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(12.dp))
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun VersionHeading(v: StudioVersion, apk: ProjectApk?) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.padding(top = 10.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        if (v.apkPath != null) Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
            if (apk != null) StudioApkIcon(apk)
            else StudioIconTile(StudioSymbol.Package, size = 42.dp, accented = true)
        }
        Column(Modifier.weight(1f)) {
            Text(v.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (v.packageName.isNotEmpty()) Text(v.packageName, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun VersionPane(v: StudioVersion, versions: List<StudioVersion>, queue: StudioQueue,
    task: StudioTaskRecord?, busy: Boolean, onIcon: (ProjectApk) -> Unit,
    deselect: () -> Unit, perform: (suspend () -> String?) -> Unit,
    refresh: () -> Unit, onProject: (StudioTaskRecord?) -> Unit, onTask: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val project = queue.project
    val library = queue.library
    val target = Uri.parse(v.project)
    val latest = versions.firstOrNull { it.apkPath != null }
    val source = v.source
    var path by rememberSaveable { mutableStateOf(v.files.keys.firstOrNull()) }
    var exportPath by rememberSaveable { mutableStateOf<String?>(null) }
    var dialog by rememberSaveable { mutableStateOf("") }
    var copyName by rememberSaveable { mutableStateOf(v.name.take(50) + "-copy") }
    var comparison by rememberSaveable { mutableStateOf(v.previous) }
    var expand by rememberSaveable { mutableStateOf(false) }
    var installed by remember { mutableStateOf<Boolean?>(null) }
    var local by remember { mutableStateOf<String?>(null) }
    val snapshot = remember(v) { AndroidProjectTree(context, target) }
    val grant = target.originalGrant()
    val canRead = context.contentResolver.persistedUriPermissions.any { it.isReadPermission && it.uri == grant }
    val regrant = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { picked ->
        if (picked != null) perform {
            check(picked == grant) { "授权目录与作品原目录不符" }
            if (target == grant) project.select(grant) else project.selectWorkspace(grant)
            project.reopen(target, v.name)
            refresh()
            "目录已重新授权"
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val file = exportPath
        if (uri != null && file != null) perform {
            withContext(Dispatchers.IO) { library.export(context, v, file, uri) }
        }
    }
    val installation = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        perform {
            val matches = withContext(Dispatchers.IO) { v.installed(context) }
            installed = matches
            if (matches) "已核验所选版本" else "安装未确认，已保留此版本"
        }
    }
    fun startInstall() = perform {
        val file = withContext(Dispatchers.IO) { library.file(v, requireNotNull(v.apkPath)) }
        installation.launch(project.installIntent(ProjectApk(file, v.packageName)))
        null
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) startInstall()
        else perform { "未获安装来源授权" }
    }
    val active by queue.active.collectAsState()
    val editable = active?.record?.target != v.project && !busy
    val other = versions.find { it.id == comparison }
    val apkFile = v.apkPath
    LaunchedEffect(v, canRead) {
        withContext(Dispatchers.IO) {
            if (apkFile != null) {
                try {
                    onIcon(ProjectApk(library.file(v, apkFile), v.packageName))
                    installed = v.installed(context)
                } catch (e: Exception) { local = e.message }
            }
            if (canRead && source.isNotEmpty()) {
                local = try {
                    val input = snapshot.createBuildSnapshot().use { SourceInput.read(it.root, emptyList()) }
                    if (input.stamps == v.source && input.omitted.isEmpty()) "当前源码匹配" else "当前源码有变化"
                } catch (e: Exception) { e.message }
            }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (v.summary.isNotBlank()) Text(v.summary, maxLines = 4, overflow = TextOverflow.Ellipsis)
        if (!canRead) TextButton(onClick = { regrant.launch(grant) }) { Text("重新授权原工程目录") }
        if (local != null || (canRead && source.isNotEmpty())) Text(local.orEmpty(), color = colors.onSurfaceVariant)
        val status = listOfNotNull(if (latest?.id == v.id) "最近成功构建" else null,
            if (installed == true) "已安装本版" else if (apkFile != null) "未核验本版安装" else null)
        if (status.isNotEmpty()) Text(status.joinToString(" · "), color = colors.primary)
        if (apkFile != null) Text(v.tests.ifBlank { "未运行或未记录测试" })
        if ("window" in v.evidence) {
            val image by produceState<Uri?>(null, v.evidence["window"]) {
                value = withContext(Dispatchers.IO) { Uri.fromFile(library.screenshotFile(v)) }
            }
            val window = image
            val preview = Modifier.widthIn(max = 480.dp).fillMaxWidth().aspectRatio(1.5f)
                .align(Alignment.CenterHorizontally)
            if (window != null) BuildScreenshotImage(window, preview) else Spacer(preview)
        }
        v.evidence.filterKeys { it != "window" }.forEach { (type, result) ->
            SelectionContainer { Text("$type\n$result", style = MaterialTheme.typography.bodyMedium) }
        }
        if (v.files.size > 1) v.files.keys.forEach { item ->
            ToolRow(item, StudioSymbol.File, { path = item }, selected = item == path)
        }
        path?.let { file ->
            val bytes = v.sizes.getValue("files/$file")
            Text("$file · $bytes 字节", fontWeight = FontWeight.Medium)
            if (file != apkFile) {
                val text by produceState("", file) {
                    value = withContext(Dispatchers.IO) {
                        try { library.file(v, file).readText() } catch (e: Exception) { e.message.orEmpty() }
                    }
                }
                if (file.isSvg() && text.isNotEmpty()) StudioSvgPreview(text, Modifier.fillMaxWidth().height(268.dp))
                else SelectionContainer { Text(text.take(6000), fontFamily = FontFamily.Monospace) }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (file == apkFile) {
                    Button(onClick = {
                        if (context.packageManager.canRequestPackageInstalls()) startInstall()
                        else permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
                    }) { Text("安装") }
                    OutlinedButton(onClick = { perform {
                        withContext(Dispatchers.IO) {
                            library.file(v, file)
                            installed = v.installed(context)
                            check(installed == true) { "已安装应用与所选版本不匹配，请先安装本版" }
                        }
                        context.startActivity(checkNotNull(context.packageManager.getLaunchIntentForPackage(v.packageName)) { "没有可启动入口" })
                        null
                    } }) { Text("运行") }
                }
                OutlinedButton(onClick = { exportPath = file; save.launch(file.substringAfterLast('/')) }) { Text("导出") }
                OutlinedButton(onClick = { perform {
                    context.startActivity(withContext(Dispatchers.IO) { library.share(context, v, file) })
                    null
                } }) { Text("分享") }
            }
            TextButton(onClick = { expand = !expand }) { Text(if (expand) "收起版本信息" else "版本信息与校验值") }
            StudioDisclosure(expand) {
                SelectionContainer {
                    Text("ID  ${v.id}\nSHA-256  ${v.files[file]}\n签名  ${v.certificate.ifBlank { "无" }}\n${Uri.decode(v.project)}",
                        style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
        if (canRead) ToolRow("继续开发", StudioSymbol.Edit, { perform {
            project.reopen(target, v.name)
            onProject(task)
            null
        } })
        if (task != null) ToolRow("查看来源任务", StudioSymbol.History, { onTask(task.changeId) })
        if (v.omitted.isNotEmpty()) Text("无法完整恢复 · ${v.omitted}", color = colors.onSurfaceVariant)
        if (source.isNotEmpty()) {
            ToolRow("源码与版本对比", StudioSymbol.Git, { dialog = "比较" }, "${source.size} 个文件")
            if (v.restorable) {
                ToolRow("从此版本创建副本", StudioSymbol.Plus, { dialog = "创建副本" }, enabled = !busy)
                if (canRead && latest != null && latest.id != v.id)
                    ToolRow("恢复工程源码", StudioSymbol.Refresh, { dialog = "恢复源码" }, enabled = editable)
            }
        }
        ToolRow("删除此归档", StudioSymbol.Unlink, { dialog = "删除归档" }, Formatter.formatFileSize(context, v.size), enabled = editable)
        Spacer(Modifier.height(24.dp))
    }
    if (dialog == "比较") VersionComparison(v, versions, other, library, { comparison = it }, { dialog = "" })
    else if (dialog.isNotEmpty()) AlertDialog(onDismissRequest = { dialog = "" }, title = { Text(dialog) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            when (dialog) {
                "创建副本" -> {
                    Text("工作区  ${project.workspaceName.ifBlank { "请先在工程页选择工作区" }}")
                    OutlinedTextField(copyName, { copyName = it }, label = { Text("新工程目录") })
                }
                "恢复源码" -> Text("先备份当前工程，再恢复下列文件。已安装应用保持不变。\n" +
                    v.difference(checkNotNull(latest)).joinToString("\n"))
                else -> Text("释放 ${Formatter.formatFileSize(context, v.size)}。本版产物和源码快照将被删除，原工程与其他版本保留。")
            }
        } }, confirmButton = {
            TextButton(onClick = {
                val action = dialog
                dialog = ""
                perform {
                    when (action) {
                        "创建副本" -> {
                            val workspace = requireNotNull(project.workspaceUri) { "请先选择工作区" }
                            val child = withContext(Dispatchers.IO) {
                                AndroidProjectTree(context, workspace).copyVersion(copyName, library.sources(v))
                            }
                            project.activateWorkspaceChild(child, copyName)
                            onProject(null)
                            null
                        }
                        "恢复源码" -> {
                            val count = withContext(Dispatchers.IO) {
                                val current = snapshot.createBuildSnapshot().use { SourceInput.read(it.root,
                                    listOf(ModelVault(context).load()?.key.orEmpty(), StudioExtensionVault(context).load().mcpToken)) }
                                val conflicts = versionConflicts(checkNotNull(latest).source, current.stamps) + current.omitted
                                check(conflicts.isEmpty()) { "存在外部修改 · " + conflicts.take(5).joinToString() }
                                val backup = library.save(v.project, v.name, null, current, summary = "恢复前备份")
                                val journal = ProjectChangeJournal(context.filesDir.resolve("project-changes"))
                                val changes = journal.edit(ProjectChangeJournal.projectKey(target), backup.id, "恢复源码 · ${v.name}")
                                AndroidProjectTree(context, target, changes).restoreVersion(library.sources(v), current.stamps)
                            }
                            if (project.uri == target) project.rememberApk(null)
                            refresh()
                            "已恢复 $count 个文件"
                        }
                        else -> {
                            withContext(Dispatchers.IO) { library.remove(v) }
                            deselect()
                            refresh()
                            "已删除归档"
                        }
                    }
                }
            }) { Text(dialog) }
        }, dismissButton = { TextButton(onClick = { dialog = "" }) { Text("取消") } })
}

@Composable
private fun VersionComparison(v: StudioVersion, versions: List<StudioVersion>, other: StudioVersion?,
    library: StudioLibrary, compare: (String) -> Unit, close: () -> Unit) {
    ToolDialogFrame("源码与版本对比", StudioSymbol.Git, close) {
        var path by remember(other) { mutableStateOf("") }
        val candidates = versions.filter { it.source.isNotEmpty() && it.id != v.id }
        StudioChoices(candidates.map { "对比版本 ${versions.size - versions.indexOf(it)}" }, candidates.indexOf(other)) {
            compare(candidates[it].id)
        }
        LazyColumn(Modifier.weight(1f)) {
            items((v.source.keys + other?.source.orEmpty().keys).sorted()) { file ->
                val changed = v.source[file] != other?.source?.get(file)
                ToolRow(file, if (changed) StudioSymbol.Git else StudioSymbol.File,
                    { path = if (path == file) "" else file }, if (changed && other != null) "有变化" else null)
                StudioDisclosure(path == file) {
                    val change by produceState<ProjectChangeJournal.Change?>(null, file, other) {
                        value = withContext(Dispatchers.IO) {
                            fun read(version: StudioVersion) = if (version.source.containsKey(file))
                                library.file(version, file, true).readText() else null
                            ProjectChangeJournal.Change(file, other?.let(::read), read(v), false)
                        }
                    }
                    change?.let {
                        if (it.before == it.after) SelectionContainer { Text(it.after.orEmpty().take(16000), fontFamily = FontFamily.Monospace) }
                        else Column(Modifier.heightIn(max = 360.dp)) { FileChangeDiff(it) }
                    }
                }
            }
        }
    }
}
