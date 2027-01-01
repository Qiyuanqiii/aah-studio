package dev.aah.lab

import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun StudioLibraryPage(queue: StudioQueue, selected: String, close: () -> Unit,
    onProject: (StudioTaskRecord?) -> Unit, onTask: (String) -> Unit, selectVersion: (String) -> Unit,
    startWorkEnabled: Boolean, startWork: () -> Unit) {
    val library = queue.library
    val libraryRevision by library.revision.collectAsState()
    val app = LocalContext.current
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    val records by queue.records.collectAsState()
    var listing by remember { mutableStateOf<LibraryBrowseResult?>(null) }
    var loadError by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    var search by rememberSaveable { mutableStateOf("") }
    var storage by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberLazyListState()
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
    LaunchedEffect(revision, libraryRevision) {
        loadError = ""
        try { listing = withContext(Dispatchers.IO) { library.browse() } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { listing = null; loadError = "无法加载作品库，${e.message ?: "请重试"}" }
    }
    val entries = listing?.versions.orEmpty()
    val partial = listing?.complete == false
    val works = remember(entries) { entries.groupBy { it.project } }
    val filtered = remember(works, search) {
        val query = search.trim()
        works.values.mapNotNull { history -> matchingLibraryVersion(history, query) }
            .sortedByDescending { it.date }
    }
    val version = entries.find { it.id == selected } ?: entries.find { selected.isNotEmpty() && it.change == selected }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 744.dp && entries.isNotEmpty()
        val detail = (!wide || partial) && version != null
        val current = version ?: filtered.firstOrNull()?.takeIf { wide && selected.isEmpty() }
        StudioPageFrame(if (detail) stringResource(R.string.studio_home_work_detail) else stringResource(StudioPage.LIBRARY.label), { if (detail) selectVersion("") else close() }, detail = detail, actions = {
            if (!partial && entries.isNotEmpty()) TextButton(onClick = { focus.clearFocus(); storage = true }, enabled = !busy) {
                Text(if (detail) "存储" else "存储空间")
            }
        }) {
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize()) {
                    if (loadError.isNotBlank()) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(loadError, Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis, color = colors.error)
                            TextButton(onClick = { revision++ }) { Text("重试") }
                        }
                    }
                    if (partial) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("有 ${listing?.unreadable} 个版本的索引未能读取。目前只可浏览已读取的归档。", Modifier.weight(1f),
                                color = colors.error)
                            TextButton(onClick = { revision++ }) { Text("重试") }
                        }
                        PartialLibraryBrowser(library, entries, version, selected, selectVersion)
                    } else if (listing != null && entries.isEmpty() && loadError.isEmpty()) {
                        if (selected.isEmpty()) {
                            StudioEmptyState(StudioSymbol.Package, stringResource(R.string.studio_home_no_works),
                                if (queue.project.uri == null) stringResource(R.string.studio_home_new_project) else stringResource(R.string.studio_home_go_build), startWork, enabled = startWorkEnabled)
                        } else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("未找到原版本", color = colors.onSurfaceVariant)
                        }
                    } else if (entries.isNotEmpty()) {
                        StudioListDetail(wide, 304.dp, current, "work detail", keyOf = { it.project }, list = {
                            Column(Modifier.fillMaxSize()) {
                                OutlinedTextField(search, {
                                    search = it
                                    selectVersion("")
                                    scroll.requestScrollToItem(0)
                                }, label = { Text("搜索作品、包名或文件", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                                    trailingIcon = {
                                        if (search.isNotEmpty()) StudioIconButton(StudioSymbol.Close, "清空搜索", onClick = {
                                            search = ""
                                            selectVersion("")
                                            scroll.requestScrollToItem(0)
                                        })
                                    }, shape = MaterialTheme.shapes.medium)
                                if (selected.isNotEmpty() && version == null)
                                    Text("未找到原版本", Modifier.padding(12.dp), color = colors.error)
                                if (filtered.isEmpty()) {
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                        Text("没有匹配的作品", color = colors.onSurfaceVariant, modifier = Modifier.padding(12.dp))
                                    }
                                }
                                LazyColumn(state = scroll, contentPadding = PaddingValues(vertical = 4.dp)) {
                                    items(filtered, key = { it.project }) { item ->
                                        LibraryProjectRow(item, works.getValue(item.project).size,
                                            selected = current?.project == item.project, wide = wide) {
                                            focus.clearFocus()
                                            selectVersion(item.id)
                                        }
                                    }
                                }
                            }
                        }) { item ->
                            val history = works[item.project] ?: return@StudioListDetail
                            StudioSwitch(item.id, "work version", order = { id -> history.indexOfFirst { it.id == id } }) { id ->
                                val entry = history.find { it.id == id } ?: return@StudioSwitch
                                val task = records.find { it.changeId == entry.change }
                                VersionPane(entry, history, queue, task, busy, revision,
                                    select = selectVersion, perform = ::perform, refresh = { revision++ },
                                    onProject = onProject, onTask = onTask)
                            }
                        }
                    }
                }
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(12.dp))
                if (busy || listing == null && loadError.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
    if (storage && listing?.complete == true && LocalStudioActive.current) {
        val bySize = remember(entries) { entries.sortedByDescending { it.size } }
        ToolDialogFrame("存储空间", StudioSymbol.Database, { storage = false }) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp)) {
                if (entries.size > 1) item {
                    Text("共占用 ${Formatter.formatFileSize(app, entries.sumOf { it.size })}", style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(vertical = 12.dp, horizontal = 10.dp))
                }
                items(bySize, key = { it.id }) { entry ->
                    ToolRow(entry.name, if (entry.apkPath != null) StudioSymbol.Package else StudioSymbol.File, {
                        search = ""
                        selectVersion(entry.id)
                        storage = false
                    }, "${studioTime(entry.date)}   ${Formatter.formatFileSize(app, entry.size)}")
                }
            }
        }
    }
}

// Do not feed a partial history to VersionPane: it derives previous/latest versions and
// enables destructive actions. The degraded view only reads the exact selected archive.
@Composable
private fun PartialLibraryBrowser(library: StudioLibrary, entries: List<StudioVersion>,
    version: StudioVersion?, selected: String, selectVersion: (String) -> Unit) {
    var file by rememberSaveable(version?.id) { mutableStateOf<String?>(null) }
    var source by rememberSaveable(version?.id) { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize()) {
        if (version == null) {
            if (selected.isNotEmpty()) item { Text("当前无法确认所选版本") }
            items(entries, key = { it.id }) { entry ->
                ToolRow(entry.name, StudioSymbol.Package, { selectVersion(entry.id) },
                    "${studioTime(entry.date)} · ${entry.project}")
            }
        } else {
            item { Text(version.name, style = MaterialTheme.typography.headlineSmall) }
            if (version.hasSourceEvidence) item {
                ToolRow(stringResource(R.string.studio_version_compare_source), StudioSymbol.Code, { source = true })
            }
            items(version.files.keys.toList(), key = { it }) { path ->
                val previewable = !path.endsWith(".apk", ignoreCase = true)
                ToolRow(path, StudioSymbol.File, { if (previewable) file = path },
                    if (previewable) "预览" else "APK · 只读", enabled = previewable)
            }
        }
    }
    if (version == null || !LocalStudioActive.current) return
    if (source) VersionComparison(version, listOf(version), library) { source = false }
    file?.let { path ->
        ToolDialogFrame("文件预览", StudioSymbol.Eye, { file = null }) {
            ArchiveFile(library, version, path, Modifier.fillMaxSize(), showSource = true)
        }
    }
}

@Composable
private fun LibraryProjectRow(item: StudioVersion, versionCount: Int, selected: Boolean, wide: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val highlight by animateColorAsState(if (selected) visual.selection else visual.readingPanel,
        tween(155), label = "selected project")
    val ink = if (selected) visual.onSelection else colors.onSurface
    val interactions = remember { MutableInteractionSource() }
    val shape = studioSelectionShape()
    Surface(selected = selected, onClick = onClick,
        interactionSource = interactions,
        modifier = Modifier.studioFocusRing(interactions, shape).studioSelectionEdge(selected, shape),
        shape = shape, color = highlight, contentColor = ink) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StudioMark(if (item.apkPath == null) StudioSymbol.File else StudioSymbol.Package,
                tint = if (selected) ink else colors.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(item.name, Modifier.weight(1f), maxLines = 2,
                        style = MaterialTheme.typography.titleMedium, overflow = TextOverflow.Ellipsis)
                    if (wide) StudioListSelectionMark(selected, Modifier.padding(start = 6.dp))
                }
                val muted = if (selected) ink.copy(alpha = .86f) else colors.onSurfaceVariant
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("$versionCount 个版本",
                        style = MaterialTheme.typography.bodySmall, color = muted)
                    Text(studioTime(item.date), style = MaterialTheme.typography.bodySmall, color = muted)
                }
            }
        }
    }
}

private enum class VersionView { HISTORY, FILES, PREVIEW, INFO, EVIDENCE, COMPARE, COPY, RESTORE, DELETE }

private val StudioVersion.description: String?
    get() = summary.takeUnless { it.isBlank() || it == name || it == "本机构建 APK · $name" }

@Composable
private fun Uri.restoreLocation(): String {
    if (scheme != "content" || authority != "com.android.externalstorage.documents") return toString()
    // Segments are already decoded. Use the selected document, not its parent tree grant.
    val parts = pathSegments
    val id = when {
        parts.size == 4 && parts[0] == "tree" && parts[2] == "document" -> parts[3]
        parts.size == 2 && (parts[0] == "tree" || parts[0] == "document") -> parts[1]
        else -> return toString()
    }
    val volume = id.substringBefore(':', "").ifEmpty { return toString() }
    val storage = if (volume == "primary") stringResource(R.string.studio_version_preview_internal_storage)
        else stringResource(R.string.studio_version_preview_storage_volume, volume)
    val path = id.substringAfter(':')
    return if (path.isEmpty()) storage else "$storage / $path"
}

private data class SourceCheck(val status: String, val canRestore: Boolean = false, val copyReason: String? = null)

private fun removalReason(paths: Set<String>): String {
    val files = paths.singleOrNull()?.substringAfterLast('/') ?: "${paths.size} 个文件"
    return "无法原地恢复，需删除 $files"
}

private fun StudioVersion.checkSource(input: SourceInput, latest: StudioVersion?): SourceCheck {
    if (input.stamps == source && input.omitted.isEmpty()) return SourceCheck("当前源码匹配")
    val status = if (input.omitted.isEmpty()) "当前源码有变化" else "部分源码无法核验"
    if (!restorable || latest == null || latest.id == id) return SourceCheck(status)
    val removals = restoreRemovals(input.stamps, source)
    val reason = when {
        input.omitted.isNotEmpty() || latest.source.isEmpty() -> "无法核对全部源码，不能原地恢复"
        input.stamps != latest.source -> "当前工程与最近构建不一致，不能原地恢复"
        removals.isNotEmpty() -> removalReason(removals)
        else -> null
    }
    return SourceCheck(status, canRestore = reason == null, copyReason = reason)
}

@Composable
private fun VersionPane(v: StudioVersion, versions: List<StudioVersion>, queue: StudioQueue,
    task: StudioTaskRecord?, busy: Boolean, revision: Int, select: (String) -> Unit,
    perform: (suspend () -> String?) -> Unit, refresh: () -> Unit, onProject: (StudioTaskRecord?) -> Unit, onTask: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val project = queue.project
    val library = queue.library
    val target = Uri.parse(v.project)
    val latest = versions.firstOrNull { it.apkPath != null }
    val source = v.source
    val apkFile = v.apkPath
    val number = versions.size - versions.indexOf(v)
    val canCompare = remember(v, versions) { v.sourceComparisonCandidates(versions).isNotEmpty() }
    var path by rememberSaveable(v.id) { mutableStateOf(apkFile ?: v.files.keys.firstOrNull()) }
    var exportPath by rememberSaveable(v.id) { mutableStateOf<String?>(null) }
    var view by rememberSaveable(v.id) { mutableStateOf<VersionView?>(null) }
    var copyName by rememberSaveable(v.id) { mutableStateOf(v.name.take(50) + "-copy") }
    var icon by remember(v.id) { mutableStateOf<ProjectApk?>(null) }
    var installed by remember(v.id) { mutableStateOf<Boolean?>(null) }
    var apkError by remember(v.id) { mutableStateOf("") }
    val close = { view = null }
    val snapshot = remember(v) { AndroidProjectTree(context, target) }
    val grant = target.originalGrant()
    val canRead = context.contentResolver.persistedUriPermissions.any { it.isReadPermission && it.uri == grant }
    var local by remember(v.id, latest?.id, canRead, revision) { mutableStateOf<SourceCheck?>(null) }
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
    val active by queue.active.collectAsState()
    val records by queue.records.collectAsState()
    val reserved = studioProjectReserved(v.project, active?.record, records)
    val editable = !reserved && !busy
    val workspaceReserved = studioProjectReserved(project.workspaceUri?.toString(), active?.record, records)
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    LaunchedEffect(v.id, apkFile, lifecycle) {
        if (apkFile == null || lifecycle != Lifecycle.State.RESUMED) return@LaunchedEffect
        try {
            if (icon == null) icon = withContext(Dispatchers.IO) { ProjectApk(library.file(v, apkFile), v.packageName) }
            installed = withContext(Dispatchers.IO) { v.installed(context) }
            apkError = ""
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { installed = null; apkError = e.message ?: "无法核验 APK" }
    }
    LaunchedEffect(v.id, latest?.id, canRead, revision, lifecycle, reserved) {
        if (reserved || !canRead || source.isEmpty() || lifecycle != Lifecycle.State.RESUMED) return@LaunchedEffect
        local = try {
            withContext(Dispatchers.IO) {
                val input = snapshot.createBuildSnapshot().use { SourceInput.read(it.root, emptyList()) }
                v.checkSource(input, latest)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { SourceCheck(e.message ?: "无法核对工程源码") }
        if (view == VersionView.RESTORE && local?.canRestore != true) close()
    }
    fun install() = perform {
        val path = checkNotNull(v.apkPath)
        val file = withContext(Dispatchers.IO) { library.file(v, path) }
        val receipt = queue.foreground().installation.installArchived(
            ProjectApk(file, v.packageName), v.files.getValue(path), v.certificate,
        )
        check(receipt["status"] == JsonPrimitive("installed"))
        installed = true
        "已安装并核验所选版本"
    }
    fun launch() = perform {
        installed = withContext(Dispatchers.IO) {
            library.file(v, requireNotNull(apkFile))
            v.installed(context)
        }
        check(installed == true) { "未找到匹配的应用，请先安装本版" }
        context.startActivity(checkNotNull(context.packageManager.getLaunchIntentForPackage(v.packageName)) { "没有可启动入口" })
        null
    }
    suspend fun restore() = withContext(Dispatchers.IO) {
        queue.withProjectWrite(v.project) {
            val current = snapshot.createBuildSnapshot().use { SourceInput.read(it.root,
                listOf(ModelVault(context).loadApiKey()?.key.orEmpty(), StudioExtensionVault(context).load().mcpToken)) }
            check(current.omitted.isEmpty()) { "部分源码无法核验，请创建副本 · " + current.omitted.take(5).joinToString() }
            val conflicts = versionConflicts(checkNotNull(latest).source, current.stamps)
            check(conflicts.isEmpty()) { "工程已变化，请创建副本 · " + conflicts.take(5).joinToString() }
            val removals = restoreRemovals(current.stamps, v.source)
            check(removals.isEmpty()) { removalReason(removals) + "，请创建副本" }
            val files = library.sources(v)
            val backup = library.save(v.project, v.name, null, current, summary = "恢复前备份")
            val journal = ProjectChangeJournal(context.filesDir.resolve("project-changes"))
            val changes = journal.edit(ProjectChangeJournal.projectKey(target), backup.id, "恢复源码 · ${v.name}")
            AndroidProjectTree(context, target, changes).restoreVersion(files, current.stamps)
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (apkFile != null) {
                val artifact = icon
                if (artifact != null) StudioApkIcon(artifact)
                else StudioIconTile(StudioSymbol.Package, size = 44.dp, accented = true)
            }
            Column(Modifier.weight(1f)) {
                Text(v.name, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val date = studioTime(v.date)
                Text(if (versions.size > 1) "版本 $number   $date" else date,
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            if (versions.size > 1) TextButton(onClick = { view = VersionView.HISTORY }, enabled = !busy) {
                Text("历史版本")
            }
        }
        path?.let { file ->
            val bytes = v.sizes.getValue("files/$file").toLong()
            val size = Formatter.formatFileSize(context, bytes)
            if (v.files.size > 1) ToolRow(file, StudioSymbol.Files, { view = VersionView.FILES },
                "$size   共 ${v.files.size} 个文件", enabled = !busy)
            else Text(if (file == apkFile) v.packageName else file, style = MaterialTheme.typography.bodyMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (v.files.size == 1) Text(if (file == apkFile) "APK   $size" else size,
                    style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                if (file == apkFile) {
                    if (versions.size > 1 && latest?.id == v.id)
                        Text("最近成功构建", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                    installed?.let { matches ->
                        Text(if (matches) "已安装本版" else "未检测到本版",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (matches) LocalStudioVisuals.current.success else colors.onSurfaceVariant)
                    }
                }
            }
            if (file == apkFile && apkError.isNotBlank()) ToolNotice(apkError, error = true)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (file == apkFile) {
                    if (installed == true) {
                        StudioButton(onClick = ::launch, enabled = !busy) { Text("运行") }
                        OutlinedButton(onClick = ::install, enabled = !busy) { Text("重新安装") }
                    } else {
                        StudioButton(onClick = ::install, enabled = !busy) { Text("安装") }
                    }
                } else StudioButton(onClick = { view = VersionView.PREVIEW }) { Text("预览") }
                TextButton(onClick = { perform {
                    exportPath = file
                    save.launch(file.substringAfterLast('/'))
                    null
                } }, enabled = !busy) { Text("导出") }
                TextButton(onClick = { perform {
                    context.startActivity(withContext(Dispatchers.IO) { library.share(context, v, file) })
                    null
                } }, enabled = !busy) { Text("分享") }
            }
            if (file.isSvg()) {
                ArchiveFile(library, v, file, Modifier.fillMaxWidth().height(174.dp))
            }
        }
        v.description?.let { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium) }
        HorizontalDivider(color = colors.outlineVariant)
        if (canRead) ToolRow("继续开发", StudioSymbol.Edit, { perform {
            project.reopen(target, v.name)
            onProject(task)
            null
        } }, local?.status, enabled = !busy)
        else ToolRow("重新授权原工程目录", StudioSymbol.FolderOpen, { perform { regrant.launch(grant); null } },
            Uri.decode(grant.lastPathSegment.orEmpty()), enabled = !busy)
        if (task != null) ToolRow("查看来源任务", StudioSymbol.History, { onTask(task.changeId) }, enabled = !busy)
        if (apkFile != null || v.evidence.isNotEmpty()) ToolRow("测试与验收", StudioSymbol.Check, { view = VersionView.EVIDENCE },
            if (v.tests.isBlank() && v.evidence.isEmpty()) "未记录测试或验收结果" else null)
        ToolRow("版本信息与校验值", StudioSymbol.Shield, { view = VersionView.INFO })
        if (v.omitted.isNotBlank()) {
            // Older manifests store this sentence, rather than a filename, when there was no snapshot.
            // Translate it for display only; comparison never interprets omitted paths or this sentence.
            val message = if (source.isEmpty() && v.omitted == "没有对应的源码快照")
                stringResource(R.string.studio_version_compare_no_content)
            else stringResource(R.string.studio_version_compare_omitted_detail, v.omitted)
            Text(message, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (v.hasSourceEvidence) {
            ToolRow(stringResource(if (canCompare) R.string.studio_version_compare_title else R.string.studio_version_compare_source),
                if (canCompare) StudioSymbol.Git else StudioSymbol.Code,
                { view = VersionView.COMPARE }, pluralStringResource(R.plurals.studio_version_archived_files, source.size, source.size))
        }
        if (v.restorable) {
            ToolRow("从此版本创建副本", StudioSymbol.Plus, { view = VersionView.COPY }, local?.copyReason, enabled = !busy)
            if (local?.canRestore == true)
                ToolRow("恢复工程源码", StudioSymbol.Refresh, { view = VersionView.RESTORE }, enabled = editable)
        }
        HorizontalDivider(color = colors.outlineVariant)
        if (reserved) Text("任务占用工程，暂时无法恢复源码或删除归档。", color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
        ToolRow("删除此归档", StudioSymbol.Unlink, { view = VersionView.DELETE },
            Formatter.formatFileSize(context, v.size), enabled = editable)
        Spacer(Modifier.height(16.dp))
    }
    if (!LocalStudioActive.current) return
    when (val dialog = view) {
        null -> Unit
        VersionView.HISTORY -> ToolDialogFrame("历史版本", StudioSymbol.History, close) {
            val list = rememberLazyListState(initialFirstVisibleItemIndex = (versions.indexOf(v) - 1).coerceAtLeast(0))
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(vertical = 8.dp)) {
                itemsIndexed(versions, key = { _, entry -> entry.id }) { index, entry ->
                    val kind = when {
                        entry.apkPath != null -> "APK"
                        entry.files.isNotEmpty() -> "${entry.files.size} 个文件"
                        else -> "源码快照"
                    }
                    ToolRow("版本 ${versions.size - index}   ${studioTime(entry.date)}",
                        if (entry.apkPath != null) StudioSymbol.Package else StudioSymbol.File, {
                            close()
                            select(entry.id)
                        }, listOfNotNull(kind, entry.description).joinToString("   "), selected = entry.id == v.id)
                }
            }
        }
        VersionView.FILES -> ToolDialogFrame("交付文件", StudioSymbol.Files, close) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
                items(v.files.keys.toList(), key = { it }) { file ->
                    ToolRow(file, StudioSymbol.File, { path = file; close() },
                        Formatter.formatFileSize(context, v.sizes.getValue("files/$file").toLong()), selected = path == file)
                }
            }
        }
        VersionView.PREVIEW -> path?.let { file ->
            ToolDialogFrame("文件预览", StudioSymbol.Eye, close) {
                Text(file, Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                ArchiveFile(library, v, file, Modifier.weight(1f).fillMaxWidth(), showSource = true)
            }
        }
        VersionView.INFO -> ToolDialogFrame("版本信息与校验值", StudioSymbol.Shield, close) {
            SelectionContainer(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("${v.name}   版本 $number", style = MaterialTheme.typography.titleMedium)
                    v.description?.let { Text(it) }
                    Text(v.project, style = MaterialTheme.typography.bodyMedium)
                    val info = buildList {
                        add("版本 ID  ${v.id}")
                        if (v.previous.isNotBlank()) add("上版 ID  ${v.previous}")
                        if (v.buildFile.isNotBlank()) add("原文件  ${v.buildFile}")
                        if (v.packageName.isNotBlank()) add("包名  ${v.packageName}")
                        if (v.certificate.isNotBlank()) add("签名  ${v.certificate}")
                        path?.let { file ->
                            add("$file   ${v.sizes["files/$file"]} 字节")
                            add("SHA-256  ${v.files[file]}")
                        }
                    }
                    Text(info.joinToString("\n\n"), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
        VersionView.EVIDENCE -> VersionEvidence(v, library, close)
        VersionView.COMPARE -> VersionComparison(v, versions, library, close)
        VersionView.COPY, VersionView.RESTORE, VersionView.DELETE -> {
            val title = when (dialog) {
                VersionView.COPY -> "创建副本"
                VersionView.RESTORE -> stringResource(R.string.studio_version_preview_restore_title)
                else -> "删除归档"
            }
            val enabled = when (dialog) {
                VersionView.COPY -> !busy && !workspaceReserved && project.workspaceUri != null && copyName.isNotBlank() && v.restorable
                VersionView.RESTORE -> editable && local?.canRestore == true
                else -> editable
            }
            // Use the page's view: the dialog window closes before the IO operation completes.
            val haptics = rememberStudioActionHaptics(dialog == VersionView.DELETE && enabled, v.id)
            AlertDialog(onDismissRequest = close, containerColor = colors.surface, title = { Text(title) }, text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.studio_version_preview_metadata, v.name, number, studioTime(v.date)), style = MaterialTheme.typography.titleMedium)
                    when (dialog) {
                        VersionView.COPY -> {
                            if (project.workspaceUri == null) {
                                var error by remember { mutableStateOf("") }
                                val workspace = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { picked ->
                                    if (picked != null) perform {
                                        try { project.selectWorkspace(picked) }
                                        catch (e: CancellationException) { throw e }
                                        catch (e: Exception) { error = e.message ?: "无法打开工作区" }
                                        null
                                    }
                                }
                                ToolRow("选择工作区", StudioSymbol.Workspace, {
                                    error = ""
                                    try { workspace.launch(null) }
                                    catch (e: android.content.ActivityNotFoundException) { error = "找不到系统文件选择器" }
                                }, enabled = !busy)
                                if (error.isNotEmpty()) ToolNotice(error, error = true)
                            } else Text("工作区  ${project.workspaceName}")
                            if (workspaceReserved) ToolNotice("任务占用工作区，暂时无法创建副本")
                            OutlinedTextField(copyName, { copyName = it }, label = { Text("新工程目录") },
                                modifier = Modifier.fillMaxWidth(), singleLine = true, isError = copyName.isBlank())
                        }
                        VersionView.RESTORE -> {
                            Text(stringResource(R.string.studio_version_preview_restore_description))
                            Text(target.restoreLocation(), style = MaterialTheme.typography.bodySmall)
                            latest?.let {
                                val listing = remember(v, it) { v.sourceListing(it) }
                                Text(stringResource(R.string.studio_version_compare_latest, versions.size - versions.indexOf(it)),
                                    style = MaterialTheme.typography.titleSmall)
                                listing.notice?.let { notice -> Text(stringResource(notice.label)) }
                                if (listing.changes.isNotEmpty()) {
                                    val lines = listing.changes.map { (path, change) -> "${stringResource(change.label)}  $path" }
                                    Text(lines.joinToString("\n"))
                                }
                            }
                        }
                        else -> Text("将永久删除本版产物和源码快照，释放 ${Formatter.formatFileSize(context, v.size)}。原工程与其他版本会保留。")
                    }
                }
            }, confirmButton = {
                TextButton(enabled = enabled, modifier = Modifier.studioActionTouch(haptics), onClick = {
                    val confirmDeletion = haptics?.claim()
                    close()
                    perform {
                        when (dialog) {
                            VersionView.COPY -> {
                                val workspace = requireNotNull(project.workspaceUri) { "请先选择工作区" }
                                val child = withContext(Dispatchers.IO) {
                                    queue.withProjectWrite(workspace.toString()) {
                                        check(project.workspaceUri == workspace) { "工作区已切换，请重新选择目标目录" }
                                        AndroidProjectTree(context, workspace).copyVersion(copyName, library.sources(v))
                                    }
                                }
                                project.activateWorkspaceChild(child, copyName)
                                onProject(null)
                                null
                            }
                            VersionView.RESTORE -> try {
                                val count = restore()
                                if (project.uri == target) project.rememberApk(null)
                                "已恢复 $count 个文件"
                            } finally { refresh() }
                            VersionView.DELETE -> {
                                withContext(Dispatchers.IO) { queue.withProjectWrite(v.project) { library.remove(v) } }
                                confirmDeletion?.invoke()
                                select("")
                                refresh()
                                "已删除归档"
                            }
                        }
                    }
                }) { Text(title, color = if (dialog == VersionView.DELETE && enabled) colors.error else LocalContentColor.current) }
            }, dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.studio_cancel)) } })
        }
    }
}

@Composable
private fun VersionEvidence(v: StudioVersion, library: StudioLibrary, close: () -> Unit) {
    ToolDialogFrame("测试与验收", StudioSymbol.Check, close) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (v.apkPath != null) {
                Text("测试结果", style = MaterialTheme.typography.titleMedium)
                SelectionContainer { Text(v.tests.ifBlank { "未运行或未记录测试" }) }
            }
            if ("window" in v.evidence) {
                val image by produceState<Result<Uri>?>(null, v.id, v.evidence["window"]) {
                    value = try { Result.success(withContext(Dispatchers.IO) { Uri.fromFile(library.screenshotFile(v)) }) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { Result.failure(e) }
                }
                Text("运行截图", style = MaterialTheme.typography.titleMedium)
                val uri = image?.getOrNull()
                when {
                    uri != null -> BuildScreenshotImage(uri, Modifier.fillMaxWidth().heightIn(max = 480.dp))
                    image == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    else -> ToolNotice("截图缺失或校验失败", error = true)
                }
            }
            v.evidence.filterKeys { it != "window" }.forEach { (type, result) ->
                Text(type, style = MaterialTheme.typography.titleMedium)
                SelectionContainer { Text(result, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

@Composable
private fun ArchiveFile(
    library: StudioLibrary, version: StudioVersion, file: String, modifier: Modifier, showSource: Boolean = false,
) = key(version.id, file) {
    val markup = file.hasOfflinePreview
    var preview by rememberSaveable { mutableStateOf(true) }
    var pages by remember { mutableStateOf(listOf(ProjectTextPosition())) }
    val first = pages.last()
    val firstPage = pages.size == 1
    val content = key(first) {
        produceState<Result<ProjectTextPage>?>(null) {
            value = try {
                Result.success(runInterruptible(Dispatchers.IO) {
                    // Validate and read the immutable archive, never its live project counterpart.
                    val stored = library.file(version, file)
                    if (!markup) ProjectTextPage(stored.readText())
                    else {
                        val full = firstPage && stored.length() <= MAX_OFFLINE_PREVIEW_BYTES
                        ProjectTextReader(stored.inputStream()).use { source ->
                            val limit = if (full) MAX_OFFLINE_PREVIEW_BYTES + 1 else 12_000
                            source.readPage(first, limit, if (full) limit else 250)
                        }
                    }
                })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }.value
    }
    val page = content?.getOrNull()
    val canPreview = markup && firstPage && page != null && page.next == null
    val paged = markup && page != null && !canPreview
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (showSource && canPreview) StudioFilePreviewModes(file, preview, { preview = it })
        if (paged) StudioPreviewPagedNotice()
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            when {
                content == null -> CircularProgressIndicator()
                page == null -> ToolNotice(content.exceptionOrNull()?.message ?: "无法读取文件", error = true)
                paged && !showSource -> Unit
                else -> StudioFilePreviewBody(file, page.content, canPreview, preview,
                    loadAssets = { path, html -> library.openOfflinePreviewAssets(version, path, html) },
                    assetsNotice = "本版缺少部分关联资源，仅显示此版本已归档的内容。") {
                    ArchiveText(page.content)
                }
            }
        }
        if (showSource && paged) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                StudioIconButton(StudioSymbol.Back, "上一页", enabled = pages.size > 1,
                    onClick = { if (pages.size > 1) pages = pages.dropLast(1) })
                Text("第 ${pages.size} 页", style = MaterialTheme.typography.labelLarge)
                val next = page?.next
                StudioIconButton(StudioSymbol.Chevron, "下一页", enabled = next != null,
                    onClick = { if (next != null) pages = pages + next })
            }
        }
    }
}

@Composable
private fun ArchiveText(text: String) {
    if (text.isEmpty()) Text(stringResource(R.string.studio_version_compare_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
    else {
        val lines = remember(text) { text.lines() }
        SelectionContainer {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
                items(lines) { line ->
                    Text(line, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private val StudioSourceNotice.label get() = when (this) {
    StudioSourceNotice.BROWSE_PARTIAL -> R.string.studio_version_compare_browse_partial
    StudioSourceNotice.NO_CONTENT -> R.string.studio_version_compare_no_content
    StudioSourceNotice.NO_CONTENT_EITHER -> R.string.studio_version_compare_no_content_either
    StudioSourceNotice.PARTIAL -> R.string.studio_version_compare_partial
    StudioSourceNotice.PARTIAL_MATCH -> R.string.studio_version_compare_partial_equal
    StudioSourceNotice.MATCH -> R.string.studio_version_compare_equal
}

private val StudioSourceChange.label get() = when (this) {
    StudioSourceChange.ADDED -> R.string.studio_version_compare_added
    StudioSourceChange.DELETED -> R.string.studio_version_compare_deleted
    StudioSourceChange.MODIFIED -> R.string.studio_version_compare_modified
    StudioSourceChange.CURRENT_UNAVAILABLE -> R.string.studio_version_compare_missing_current
    StudioSourceChange.OTHER_UNAVAILABLE -> R.string.studio_version_compare_missing_other
}

// A comparison can show source text or a UI resource, never an exception's diagnostic text.
internal sealed interface StudioComparisonFilePreview {
    data class Notice(val label: Int) : StudioComparisonFilePreview
    data class Content(val change: ProjectChangeJournal.Change, val text: String) : StudioComparisonFilePreview
}

internal fun comparisonFilePreview(read: Result<ProjectChangeJournal.Change>): StudioComparisonFilePreview {
    val change = read.getOrNull()
    val text = change?.after ?: change?.before
    return if (change == null || text == null) StudioComparisonFilePreview.Notice(R.string.studio_version_compare_read_error)
        else StudioComparisonFilePreview.Content(change, text)
}

@Composable
private fun VersionComparison(v: StudioVersion, versions: List<StudioVersion>, library: StudioLibrary, close: () -> Unit) {
    var comparison by rememberSaveable(v.id) { mutableStateOf(v.previous) }
    var path by rememberSaveable(v.id) { mutableStateOf<String?>(null) }
    val candidates = remember(v, versions) { v.sourceComparisonCandidates(versions) }
    val other = candidates.find { it.id == comparison }
    val listing = remember(v, other) { v.sourceListing(other) }
    val list = rememberLazyListState()
    val back: () -> Unit = { path = null }
    val title = if (path != null) {
        if (other != null) R.string.studio_version_compare_file else R.string.studio_version_compare_source
    } else if (candidates.isEmpty()) R.string.studio_version_compare_source else R.string.studio_version_compare_title
    ToolDialogFrame(stringResource(title), StudioSymbol.Git, close, onBack = if (path == null) null else back,
        dismissLabel = stringResource(R.string.studio_close), navigationBackLabel = stringResource(R.string.studio_message_save_back),
        onRequestDismiss = if (path == null) close else back) {
        StudioSwitch(path, "version file", layered = true, order = { if (it == null) 0 else 1 }) { file ->
            Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                if (file == null) {
                    if (candidates.isNotEmpty()) {
                        StudioChoices(listOf(stringResource(R.string.studio_version_compare_current)) + candidates.map {
                            stringResource(R.string.studio_version_compare_other, versions.size - versions.indexOf(it))
                        },
                            if (other == null) 0 else candidates.indexOf(other) + 1) {
                            comparison = candidates.getOrNull(it - 1)?.id.orEmpty()
                            list.requestScrollToItem(0)
                        }
                    }
                    LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(vertical = 8.dp)) {
                        listing.notice?.let { notice ->
                            item { ToolNotice(stringResource(notice.label)) }
                        }
                        items(listing.paths, key = { it }) { item ->
                            val change = listing.changes[item]?.let { stringResource(it.label) }
                            val folder = item.substringBeforeLast('/', "").ifEmpty { null }
                            val detail = listOfNotNull(change, folder).joinToString(" · ").ifEmpty { null }
                            ToolRow(item.substringAfterLast('/'), if (change == null) StudioSymbol.File else StudioSymbol.Git,
                                { path = item }, detail)
                        }
                    }
                } else key(library, v.id, other?.id, file) {
                    val kind = listing.changes[file]
                    val change by produceState<Result<ProjectChangeJournal.Change>?>(null) {
                        value = try {
                            Result.success(withContext(Dispatchers.IO) {
                                fun read(version: StudioVersion) = if (version.source.containsKey(file))
                                    library.file(version, file, true).readText() else null
                                ProjectChangeJournal.Change(file, other?.let(::read), read(v), false)
                            })
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { Result.failure(e) }
                    }
                    when (val preview = change?.let(::comparisonFilePreview)) {
                        null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        is StudioComparisonFilePreview.Notice -> ToolNotice(stringResource(preview.label), error = true)
                        is StudioComparisonFilePreview.Content -> if (kind?.showDiff == true && preview.change.before != preview.change.after) {
                            FileChangeDiff(preview.change)
                        } else {
                            val note = when (kind) {
                                StudioSourceChange.CURRENT_UNAVAILABLE -> stringResource(R.string.studio_version_compare_show_other)
                                StudioSourceChange.OTHER_UNAVAILABLE -> stringResource(R.string.studio_version_compare_show_current)
                                else -> null
                            }
                            ToolRow(file, StudioSymbol.File, null, note)
                            ArchiveText(preview.text)
                        }
                    }
                }
            }
        }
    }
}
