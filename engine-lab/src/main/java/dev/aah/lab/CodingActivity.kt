package dev.aah.lab

import android.os.Bundle
import android.net.Uri
import android.util.Log
import android.content.Intent
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

open class CodingActivity : ComponentActivity() {
    private companion object {
        val processTaskOwner = AtomicReference<CodingActivity?>()
        const val PENDING_GRADLE_BUILD = "pending-gradle-build"
    }

    private var running by mutableStateOf(false)
    private var recoveringGradleResult by mutableStateOf(false)
    private var output by mutableStateOf("")
    private var latestTitle by mutableStateOf("")
    private var latestReply by mutableStateOf("")
    private var latestMode by mutableStateOf<TaskMode?>(null)
    private var latestProjectUri by mutableStateOf<String?>(null)
    private val sessionSummary by lazy { getSharedPreferences("studio-last-task", MODE_PRIVATE) }
    private val taskStore by lazy { StudioTaskStore(File(filesDir, "studio-task.json")) }
    private var savedTask: StudioTaskRecord? = null
    private var activeTask: StudioTaskExecution? = null
    private var checkedInterruptedTask = false
    private var job: Job? = null
    private val vault by lazy { ModelVault(this) }
    private val directory by lazy { File(filesDir, "workspace") }
    private val logFile by lazy { File(filesDir, "last-task.txt") }
    private var settings by mutableStateOf<ProviderSettings?>(null)
    private val approvalPreferences by lazy { getSharedPreferences("studio-approval", MODE_PRIVATE) }
    private var approvalMode by mutableStateOf(ApprovalMode.REQUEST)
    private var pendingApproval by mutableStateOf<PendingApproval?>(null)
    private var notice by mutableStateOf("")
    private val monitor = Any()
    private val externalProject by lazy { ProjectSession(applicationContext) }
    private val changeJournal by lazy { ProjectChangeJournal(File(filesDir, "project-changes")) }
    private val gradleWorker = GradleWorkerClient(this, ::recoverGradleResult)

    private data class PendingApproval(val prompt: StudioApprovalPrompt, val answer: CompletableDeferred<String>)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gradleWorker.restorePendingBuild(savedInstanceState?.getBundle(PENDING_GRADLE_BUILD))
        enableEdgeToEdge()
        lifecycleScope.launch(Dispatchers.IO) {
            try { cleanInterruptedSqliteImports(applicationContext) }
            catch (failure: SqliteReadException) { Log.w("AAH", failure.message.orEmpty()) }
        }
        val storedApproval = approvalPreferences.getString("mode", null)
        approvalMode = ApprovalMode.entries.firstOrNull { it.name == storedApproval } ?: ApprovalMode.REQUEST
        try {
            settings = vault.load()
            if (logFile.isFile) {
                val record = logFile.readText()
                output = record.takeLast(32_000)
                latestTitle = sessionSummary.getString("title", null) ?: record.lineSequence().firstOrNull().orEmpty()
                latestReply = sessionSummary.getString("reply", null).orEmpty()
                latestMode = TaskMode.entries.firstOrNull { it.name == sessionSummary.getString("mode", null) }
                latestProjectUri = sessionSummary.getString("project", null)
            }
        } catch (e: Exception) { notice = e.message ?: "无法读取本地设置" }
        try {
            savedTask = taskStore.load()
            savedTask?.let { record ->
                if (record.status == StudioTaskStatus.RUNNING) {
                    val createdProject = latestTitle == displayText(record.task) &&
                        record.scope.mode == TaskMode.NEW_PROJECT && latestMode == TaskMode.PROJECT
                    latestTitle = displayText(record.task)
                    latestReply = ""
                    if (!createdProject) {
                        latestMode = record.scope.mode
                        latestProjectUri = record.scope.target.takeIf { record.scope.mode == TaskMode.PROJECT }
                    }
                } else if (record.status == StudioTaskStatus.COMPLETED && latestTitle == displayText(record.task)) {
                    latestReply = displayText(record.reply().orEmpty())
                }
            }
        } catch (e: Exception) { notice = "无法读取任务恢复记录" }
        val hasInterruptedTask = savedTask?.status == StudioTaskStatus.RUNNING
        setContent {
            StudioTheme {
                var page by rememberSaveable { mutableStateOf(if (hasInterruptedTask) StudioPage.SESSION else StudioPage.HOME) }
                val wide = LocalConfiguration.current.screenWidthDp >= 720
                var deskTab by rememberSaveable { mutableStateOf(DeskTab.SESSION) }
                var drafting by rememberSaveable { mutableStateOf(false) }
                var homeInstruction by rememberSaveable { mutableStateOf("") }
                var mode by rememberSaveable { mutableStateOf(
                    latestMode?.takeIf { latestProjectUri == null || latestProjectUri == externalProject.uri?.toString() }
                        ?: if (externalProject.uri == null) TaskMode.NEW_PROJECT else TaskMode.PROJECT
                ) }
                LaunchedEffect(latestMode) {
                    if (hasInterruptedTask && mode == TaskMode.NEW_PROJECT && latestMode == TaskMode.PROJECT) {
                        mode = TaskMode.PROJECT
                    }
                }
                var choosingMode by rememberSaveable { mutableStateOf(false) }
                var forgetWorkspace by rememberSaveable { mutableStateOf<Boolean?>(null) }
                var submitAfterSettings by rememberSaveable { mutableStateOf(false) }
                var codingTask by rememberSaveable { mutableStateOf("") }
                var guiTask by rememberSaveable { mutableStateOf("") }
                var guiExpected by rememberSaveable(externalProject.apk?.applicationId) { mutableStateOf("") }
                var deviceTask by rememberSaveable { mutableStateOf("") }
                var projectTask by rememberSaveable { mutableStateOf("") }
                var newProjectTask by rememberSaveable { mutableStateOf("") }
                var documentTask by rememberSaveable { mutableStateOf("") }
                var databaseTask by rememberSaveable { mutableStateOf("") }
                var database by rememberSaveable { mutableStateOf<Uri?>(null) }
                var previewDatabase by rememberSaveable { mutableStateOf(false) }
                var editScript by rememberSaveable { mutableStateOf(false) }
                var reviewingChanges by rememberSaveable { mutableStateOf(false) }
                val pickDatabase = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri?.scheme == "content") { database = uri; notice = "" }
                }
                fun chooseDatabase() = pickDatabase.launch(arrayOf("*/*"))
                var document by rememberSaveable { mutableStateOf<Uri?>(null) }
                var shizukuDocument by remember { mutableStateOf<ShizukuTextSelection?>(null) }
                var showShizukuFiles by rememberSaveable { mutableStateOf(false) }
                val pickDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri?.scheme == "content") {
                        document = uri
                        shizukuDocument = null
                        notice = ""
                    }
                }
                val sourceDocument = if (mode == TaskMode.DATABASE) database else document
                val selectedName by produceState("", sourceDocument) {
                    value = ""
                    sourceDocument?.let { uri ->
                        value = withContext(Dispatchers.IO) {
                            try { SelectedDocument.displayName(contentResolver, uri) }
                            catch (_: RuntimeException) { "已选文件" }
                        }
                    }
                }
                var editSettings by rememberSaveable { mutableStateOf(false) }
                var editFiles by rememberSaveable { mutableStateOf(false) }
                var editorPath by rememberSaveable { mutableStateOf<String?>(null) }
                val scope = rememberCoroutineScope()
                val project = externalProject
                var selectingDirectory by remember { mutableStateOf(false) }
                val controlsEnabled = !running && !recoveringGradleResult && !selectingDirectory
                fun selectDirectory(uri: Uri?, workspace: Boolean) {
                    if (uri == null) return
                    selectingDirectory = true
                    scope.launch {
                        try {
                            if (workspace) project.selectWorkspace(uri) else project.select(uri)
                            if (!workspace && wide) {
                                mode = TaskMode.PROJECT
                                drafting = false
                            }
                            notice = ""
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            notice = e.message ?: if (workspace) "无法取得工作区授权" else "无法取得工程目录授权"
                        } finally {
                            selectingDirectory = false
                        }
                    }
                }
                val chooseTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                    selectDirectory(uri, workspace = false)
                }
                val chooseWorkspace = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                    selectDirectory(uri, workspace = true)
                }
                fun showInstaller() {
                    try { startActivity(project.installIntent()) }
                    catch (e: Exception) { notice = e.message ?: "无法打开系统安装器" }
                }
                val allowInstall = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                    if (packageManager.canRequestPackageInstalls() && project.apk != null) showInstaller()
                    else notice = "系统尚未允许此应用安装 APK"
                }
                val saveApk = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")) { target ->
                    val built = project.apk
                    if (target != null && built != null) launchTask("导出 APK", TaskMode.PROJECT) { project.export(target, built); line("已导出 APK · ${built.applicationId}") }
                }
                val task = when (mode) {
                    TaskMode.CODE -> codingTask
                    TaskMode.PROJECT -> projectTask
                    TaskMode.NEW_PROJECT -> newProjectTask
                    TaskMode.DOCUMENT -> documentTask
                    TaskMode.DATABASE -> databaseTask
                    TaskMode.GUI -> guiTask
                    TaskMode.DEVICE -> deviceTask
                }
                fun updateTask(value: String) {
                    when (mode) {
                        TaskMode.CODE -> codingTask = value
                        TaskMode.PROJECT -> projectTask = value
                        TaskMode.NEW_PROJECT -> newProjectTask = value
                        TaskMode.DOCUMENT -> documentTask = value
                        TaskMode.DATABASE -> databaseTask = value
                        TaskMode.DEVICE -> deviceTask = value
                        TaskMode.GUI -> guiTask = value
                    }
                }

                fun showMode(next: TaskMode) {
                    if (!controlsEnabled) return
                    mode = next
                    page = StudioPage.SESSION
                    deskTab = DeskTab.SESSION
                    notice = ""
                }

                fun chooseDocument() = pickDocument.launch(arrayOf(
                    "text/*", "application/json", "application/xml", "application/yaml",
                    "application/javascript", "application/octet-stream"
                ))

                fun submit(instruction: String = task) {
                    if (!controlsEnabled) return
                    page = StudioPage.SESSION
                    when {
                        mode == TaskMode.PROJECT && project.uri == null -> chooseTree.launch(null)
                        mode == TaskMode.NEW_PROJECT && project.workspaceUri == null -> chooseWorkspace.launch(null)
                        mode == TaskMode.DOCUMENT && document == null && shizukuDocument == null -> chooseDocument()
                        mode == TaskMode.DATABASE && database == null -> chooseDatabase()
                        mode == TaskMode.GUI && project.apk == null -> notice = "请先构建并安装要验收的 APK"
                        mode in setOf(TaskMode.NEW_PROJECT, TaskMode.GUI) && instruction.isBlank() -> Unit
                        settings == null -> {
                            submitAfterSettings = true
                            editSettings = true
                        }
                        else -> {
                            val snapshot = if (mode == TaskMode.DOCUMENT) shizukuDocument else null
                            execute(instruction.ifBlank { mode.taskHint }, mode, sourceDocument,
                                snapshot?.path ?: selectedName, guiExpected, newConversation = drafting,
                                shizukuDocument = snapshot) {
                                projectTask = newProjectTask
                                newProjectTask = ""
                                mode = TaskMode.PROJECT
                            }
                        }
                    }
                    if (running) drafting = false
                }

                fun localBuild() {
                    if (!controlsEnabled || project.uri == null) return
                    showMode(TaskMode.PROJECT)
                    drafting = false
                    launchTask("本机构建 APK · " + project.name, TaskMode.PROJECT) { projectTools().buildApk() }
                }

                fun install() {
                    if (packageManager.canRequestPackageInstalls()) showInstaller()
                    else allowInstall.launch(Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + packageName)))
                }
                fun export() { project.apk?.let { saveApk.launch(it.applicationId + "-debug.apk") } }
                fun openSettings() { submitAfterSettings = false; editSettings = true }
                BackHandler(enabled = if (wide) deskTab != DeskTab.SESSION else page != StudioPage.HOME) {
                    if (wide) deskTab = DeskTab.SESSION else page = StudioPage.HOME
                }
                val snackbar = remember { SnackbarHostState() }
                LaunchedEffect(notice) {
                    if (notice.isNotBlank()) {
                        snackbar.showSnackbar(notice, withDismissAction = true)
                        notice = ""
                    }
                }
                val taskTools: @Composable () -> Unit = {
                    val scriptEnabled = approvalMode == ApprovalMode.FULL &&
                        (mode == TaskMode.CODE || (mode == TaskMode.PROJECT && project.uri != null))
                    when (mode) {
                        TaskMode.PROJECT -> {
                            if (!wide && project.uri != null) StudioTarget(project.name)
                            val actions = buildList {
                                if (!wide && project.uri != null) {
                                    add(StudioProjectAction(StudioSymbol.Files, "工程文件", controlsEnabled) { editFiles = true })
                                    add(StudioProjectAction(StudioSymbol.Build, "构建 APK", controlsEnabled, ::localBuild))
                                }
                                if (project.uri != null) {
                                    add(StudioProjectAction(StudioSymbol.Git, "变更审阅", controlsEnabled) { reviewingChanges = true })
                                }
                                if (!wide && project.apk != null) {
                                    add(StudioProjectAction(StudioSymbol.Package, "查看构建产物", true) { page = StudioPage.PROJECTS })
                                }
                                if (!wide || project.uri == null) {
                                    add(StudioProjectAction(StudioSymbol.FolderOpen, if (project.uri == null) "选择工程目录" else "更换工程",
                                        controlsEnabled) { chooseTree.launch(project.uri) })
                                }
                                if (scriptEnabled) add(StudioProjectAction(StudioSymbol.Terminal, "运行工程脚本", controlsEnabled) { editScript = true })
                            }
                            if (wide) StudioToolRow {
                                actions.forEach { StudioToolAction(it.symbol, it.label, it.enabled, action = it.run) }
                            } else StudioProjectActionGrid(actions)
                        }
                        TaskMode.NEW_PROJECT -> StudioToolRow {
                            StudioToolAction(StudioSymbol.Workspace, if (project.workspaceUri == null) "选择工作区" else project.workspaceName,
                                controlsEnabled) { chooseWorkspace.launch(project.workspaceUri) }
                            if (wide && project.workspaceUri != null) StudioToolAction(StudioSymbol.Unlink, "移除工作区授权", controlsEnabled) { forgetWorkspace = true }
                        }
                        TaskMode.CODE -> StudioToolRow {
                            StudioToolAction(StudioSymbol.Files, "工程文件", controlsEnabled) { editFiles = true }
                            StudioToolAction(StudioSymbol.Play, "编译测试", controlsEnabled) { drafting = false; localTest() }
                            if (scriptEnabled) StudioToolAction(StudioSymbol.Terminal, "运行工程脚本", controlsEnabled) { editScript = true }
                        }
                        TaskMode.DOCUMENT -> {
                            val name = shizukuDocument?.path ?: selectedName
                            val hasDocument = document != null || shizukuDocument != null
                            if (name.isNotBlank()) StudioTarget(name)
                            StudioToolRow {
                                StudioToolAction(StudioSymbol.File, if (hasDocument) "更换文件" else "选择文件", controlsEnabled, action = ::chooseDocument)
                                if (hasDocument) StudioToolAction(StudioSymbol.Unlink, "移除", controlsEnabled) {
                                    document = null
                                    shizukuDocument = null
                                }
                            }
                            if (shizukuDocument != null) Text("运行任务时，所选模型将读取这份文件快照。", style = MaterialTheme.typography.bodySmall)
                        }
                        TaskMode.DATABASE -> {
                            if (selectedName.isNotBlank()) StudioTarget(selectedName)
                            StudioToolRow {
                                StudioToolAction(StudioSymbol.Database, if (database == null) "选择导出的数据库" else "更换数据库", controlsEnabled, action = ::chooseDatabase)
                                if (database != null) {
                                    StudioToolAction(StudioSymbol.Eye, "查看数据表", controlsEnabled) { previewDatabase = true }
                                    StudioToolAction(StudioSymbol.Unlink, "移除", controlsEnabled) { database = null }
                                }
                            }
                            if (database != null) Text("数据表可在本机查看。运行任务时，查询结果会发送给所选模型。", style = MaterialTheme.typography.bodySmall)
                        }
                        TaskMode.GUI -> {
                            StudioTarget(project.apk?.applicationId ?: "请先构建并安装要验收的 APK")
                            if (!running) GuiVerificationControls()
                            OutlinedTextField(value = guiExpected, onValueChange = {
                                if (it.length <= 160 && it.none(Char::isISOControl)) guiExpected = it
                            }, enabled = controlsEnabled, singleLine = true, modifier = Modifier.fillMaxWidth(),
                                label = { Text("预期最终文字（留空只观察）") })
                        }
                        TaskMode.DEVICE -> StudioToolRow {
                            StudioToolAction(StudioSymbol.FolderOpen, "Android/data (Shizuku)", controlsEnabled) { showShizukuFiles = true }
                        }
                    }
                }
                val canSend = task.isNotBlank() || mode !in setOf(TaskMode.NEW_PROJECT, TaskMode.GUI)
                val currentProject = project.uri?.toString()
                val projectMode = mode == TaskMode.PROJECT || mode == TaskMode.GUI
                val sameScope = when {
                    latestMode == null -> projectMode && currentProject != null && latestTitle == "本机构建 APK · " + project.name
                    latestProjectUri != null -> projectMode && latestProjectUri == currentProject
                    else -> latestMode == mode
                }
                val title = if (sameScope) latestTitle else ""
                val showRecord = sameScope && !drafting
                Box(Modifier.fillMaxSize()) {
                    if (wide) {
                        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                            StudioDeskFrame(
                                projectName = project.name.takeIf { project.uri != null }, taskTitle = title,
                                tab = deskTab, onTab = { deskTab = it },
                                onNew = {
                                    showMode(if (project.uri == null) TaskMode.NEW_PROJECT else TaskMode.PROJECT)
                                    updateTask("")
                                    drafting = true
                                },
                                onOpen = { chooseTree.launch(project.uri) }, onSettings = ::openSettings,
                                canChangeProject = controlsEnabled, drafting = drafting,
                                onRestore = {
                                    drafting = false
                                    if (sameScope && latestMode != null) mode = requireNotNull(latestMode)
                                    deskTab = DeskTab.SESSION
                                },
                            ) { displayedTab ->
                                when (displayedTab) {
                                    DeskTab.SESSION -> StudioDeskSession(
                                        mode, project, if (showRecord) title else "",
                                        if (showRecord) output else "", if (showRecord) latestReply else "",
                                        running, task, ::updateTask, controlsEnabled, canSend, settings?.model.orEmpty(),
                                        onChooseMode = { choosingMode = true }, onSettings = ::openSettings,
                                        onRun = { submit() }, onCancel = ::cancelTask,
                                        onArtifact = { deskTab = DeskTab.BUILD }, onFiles = { deskTab = DeskTab.FILES },
                                        onSource = { path -> mode = TaskMode.PROJECT; editorPath = path; editFiles = true },
                                        tools = taskTools,
                                    )
                                    DeskTab.FILES -> key(editFiles) {
                                        DeskFiles(project, controlsEnabled, select = { chooseTree.launch(project.uri) },
                                            open = { path -> mode = TaskMode.PROJECT; editorPath = path; editFiles = true },
                                            forget = { forgetWorkspace = false })
                                    }
                                    DeskTab.BUILD -> DeskBuild(project, controlsEnabled,
                                        select = { chooseTree.launch(project.uri) }, build = ::localBuild,
                                        install = ::install, export = ::export, verify = { showMode(TaskMode.GUI) })
                                }
                            }
                        }
                    } else StudioShell(page = page, onPage = { page = it },
                        projectName = project.name.takeIf { project.uri != null },
                        artifactName = project.apk?.let { "已构建 APK · " + it.applicationId },
                        running = running, homeEnabled = controlsEnabled, homeText = homeInstruction, onHomeText = { homeInstruction = it },
                        onHomeSend = {
                            if (controlsEnabled && homeInstruction.isNotBlank()) {
                                val instruction = homeInstruction
                                mode = if (project.uri == null) TaskMode.NEW_PROJECT else TaskMode.PROJECT
                                updateTask(instruction)
                                homeInstruction = ""
                                submit(instruction)
                            }
                        },
                        onContinue = {
                            when {
                                running -> page = StudioPage.SESSION
                                project.uri != null -> showMode(TaskMode.PROJECT)
                                else -> page = StudioPage.PROJECTS
                            }
                        },
                        onChooseMode = { if (controlsEnabled) choosingMode = true },
                        onSettings = ::openSettings,
                    ) { displayedPage ->
                        if (displayedPage == StudioPage.PROJECTS) {
                            StudioProjects(project = project, enabled = controlsEnabled,
                                openProject = { showMode(TaskMode.PROJECT) },
                                createProject = {
                                    showMode(TaskMode.NEW_PROJECT)
                                    if (project.workspaceUri == null) chooseWorkspace.launch(null)
                                },
                                chooseProject = { chooseTree.launch(project.uri) },
                                chooseWorkspace = { chooseWorkspace.launch(project.workspaceUri) },
                                forget = { forgetWorkspace = it }, editor = { mode = TaskMode.PROJECT; editFiles = true },
                                build = ::localBuild, install = ::install, export = ::export,
                                verify = { showMode(TaskMode.GUI) }, privateWorkspace = { showMode(TaskMode.CODE) })
                        } else {
                            StudioSession(mode, if (showRecord) title else "", if (showRecord) output else "",
                                if (showRecord) latestReply else "", running, task, ::updateTask,
                                controlsEnabled, canSend,
                                onChooseMode = { choosingMode = true }, onRun = { submit() }, onCancel = ::cancelTask) {
                                taskTools()
                            }
                        }
                    }
                    SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 60.dp))
                }
                if (showShizukuFiles && mode == TaskMode.DEVICE) ShizukuFilesDialog(lifecycle, onUseDocument = { snapshot ->
                    showShizukuFiles = false
                    document = null
                    shizukuDocument = snapshot
                    showMode(TaskMode.DOCUMENT)
                }) { showShizukuFiles = false }
                if (previewDatabase) database?.let { DatabasePreview(it) { previewDatabase = false } }
                if (reviewingChanges) project.uri?.let { uri ->
                    ProjectChangesDialog(remember(uri) { AndroidProjectTree(applicationContext, uri) },
                        changeJournal, onChanged = { project.rememberApk(null) }, onClose = { reviewingChanges = false })
                }
                if (editScript && approvalMode == ApprovalMode.FULL) {
                    ProjectScriptDialog(run = { script, path ->
                        val tool = if (mode == TaskMode.PROJECT) projectTools()
                            else CodingWorkspace(this@CodingActivity, directory, report = {})
                        tool.runScript(script, path)
                    }, close = { editScript = false })
                }
                if (choosingMode) TaskModePicker(mode, select = { next ->
                    val fromHome = page == StudioPage.HOME
                    choosingMode = false
                    showMode(next)
                    if (fromHome && homeInstruction.isNotBlank()) {
                        updateTask(homeInstruction)
                        homeInstruction = ""
                    }
                }, close = { choosingMode = false })
                forgetWorkspace?.let { workspace ->
                    AlertDialog(onDismissRequest = { forgetWorkspace = null }, title = { Text(if (workspace) "移除工作区授权？" else "移除工程授权？") },
                        text = { Text("工程源码会保留在原目录。关联的本地 APK 需要重新构建。") },
                        confirmButton = { TextButton(onClick = {
                            if (workspace) project.forgetWorkspace() else project.forget()
                            forgetWorkspace = null
                        }) { Text("移除授权") } },
                        dismissButton = { TextButton(onClick = { forgetWorkspace = null }) { Text("取消") } })
                }
                if (editSettings && pendingApproval == null) StudioSettings(settings, approvalMode, editable = !running, saveApproval = { value ->
                    if (!running) {
                        approvalPreferences.edit().putString("mode", value.name).apply()
                        approvalMode = value
                    }
                }, dismiss = {
                    editSettings = false
                    submitAfterSettings = false
                }) { value ->
                    vault.save(value)
                    settings = value
                    notice = ""
                    editSettings = false
                    if (submitAfterSettings) {
                        submitAfterSettings = false
                        submit()
                    }
                }
                if (editFiles) {
                    if (mode == TaskMode.PROJECT && project.uri != null) {
                        val tree = remember(project.uri) { AndroidProjectTree(this@CodingActivity, requireNotNull(project.uri)) }
                        ProjectEditor(tree, initialPath = editorPath, onSaved = { change ->
                            runOnUiThread { externalProject.rememberApk(null) }
                            line(change.summary)
                        }, onClose = { editFiles = false; editorPath = null })
                    } else {
                        val workspace = remember { CodingWorkspace(this@CodingActivity, directory) {} }
                        ProjectEditor(workspace, onClose = { editFiles = false })
                    }
                }
                pendingApproval?.let { request ->
                    StudioApprovalDialog(request.prompt,
                        onAllow = { request.answer.complete(it.orEmpty()) },
                        onDeny = { request.answer.completeExceptionally(ToolApprovalDenied("用户拒绝了本次操作")) },
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        gradleWorker.savePendingBuild()?.let { outState.putBundle(PENDING_GRADLE_BUILD, it) }
    }

    override fun onDestroy() {
        if (isFinishing) gradleWorker.discardPendingBuild()
        super.onDestroy()
    }

    private fun recoverGradleResult(projectUri: Uri, result: ActivityResult) {
        recoveringGradleResult = true
        lifecycleScope.launch {
            var unpublishedApk: ProjectApk? = null
            try {
                check(externalProject.uri == projectUri) { "所选工程已变更" }
                withContext(Dispatchers.IO) {
                    runInterruptible { AndroidProjectTree(applicationContext, projectUri).checkAccess() }
                    val (apk, diagnostics) = gradleWorker.readResult(result, ::line)
                    unpublishedApk = apk
                    if (diagnostics.isNotBlank()) line(diagnostics)
                }
                check(externalProject.uri == projectUri) { "所选工程已变更" }
                val apk = checkNotNull(unpublishedApk)
                externalProject.rememberApk(apk)
                unpublishedApk = null
                line("已接收中断前的 Gradle 调试 APK · ${apk.applicationId} · ${apk.file.length()} 字节")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                line("Gradle 构建结果 · " + (failure.message ?: failure.javaClass.simpleName).lineSequence().first().take(260))
            } finally {
                unpublishedApk?.file?.delete()
                recoveringGradleResult = false
            }
        }
    }

    private fun localTest() = launchTask("本机编译测试", TaskMode.CODE) {
        val workspace = CodingWorkspace(this@CodingActivity, directory, report = ::line)
        workspace.compileTest()
    }

    private fun projectTools(protectFileClearing: Boolean = false, task: StudioTaskRecord? = null): AndroidProjectTools {
        val uri = requireNotNull(externalProject.uri) { "请先选择工程目录" }
        val changes = task?.let { changeJournal.edit(ProjectChangeJournal.projectKey(uri), it.changeId, it.task) }
        return AndroidProjectTools(this, AndroidProjectTree(this, uri, changes = changes), ::line, protectFileClearing = protectFileClearing) { artifact ->
            runOnUiThread { if (externalProject.uri == uri) externalProject.rememberApk(artifact) }
        }.also { tools ->
            if (gradleWorker.installed()) tools.gradleBuild = { tree -> gradleWorker.build(tree, externalProject.name, ::line) }
        }
    }

    private fun newProjectTools(workspaceUri: Uri, protectFileClearing: Boolean, task: StudioTaskRecord, onProjectCreated: () -> Unit): AndroidProjectTools {
        var childUri: Uri? = null
        return AndroidProjectTools(
            this, tree = null, report = ::line,
            createChild = { directoryName, applicationId, appName ->
                val created = withContext(Dispatchers.IO) {
                    AndroidProjectTree(applicationContext, workspaceUri).createChildProject(directoryName, applicationId, appName) { child ->
                        changeJournal.edit(ProjectChangeJournal.projectKey(child), task.changeId, task.task)
                    }
                }
                withContext(Dispatchers.Main.immediate) {
                    check(externalProject.workspaceUri == workspaceUri) { "工作区授权已变更，请重新创建工程" }
                    externalProject.activateWorkspaceChild(created.first, directoryName)
                    childUri = created.first.uri
                    rememberTaskScope(TaskMode.PROJECT)
                    onProjectCreated()
                }
                created
            },
            protectFileClearing = protectFileClearing,
        ) { artifact ->
            runOnUiThread {
                if (childUri != null && externalProject.uri == childUri) externalProject.rememberApk(artifact)
            }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (checkedInterruptedTask) return
        checkedInterruptedTask = true
        lifecycleScope.launch { lifecycle.withResumed { recoverInterruptedTask() } }
    }

    private fun projectTaskScope(mode: TaskMode, provider: ProviderSettings): StudioTaskScope? {
        val target = when (mode) {
            TaskMode.PROJECT -> externalProject.uri?.toString() ?: return null
            TaskMode.NEW_PROJECT -> externalProject.workspaceUri?.toString() ?: return null
            TaskMode.CODE -> null
            else -> return null
        }
        return StudioTaskScope(mode, target, provider.responsesUrl.toString(), provider.model)
    }

    private fun recoverInterruptedTask() {
        if (processTaskOwner.get() != null) return
        val record = savedTask?.takeIf { it.status == StudioTaskStatus.RUNNING } ?: return
        val scope = settings?.let { projectTaskScope(record.scope.mode, it) }
        if (record.canRestart(scope)) {
            execute(record.task, record.scope.mode, null, "", interrupted = record, onProjectCreated = {})
        } else {
            val reason = when {
                record.sideEffect != null -> "中断前开始执行 ${record.sideEffect} · 请检查操作结果"
                record.restarted -> "自动恢复时再次中断"
                else -> "模型设置或工程授权已变更"
            }
            try {
                val stopped = record.copy(status = StudioTaskStatus.INTERRUPTED, receipts = emptyList())
                taskStore.save(stopped)
                savedTask = stopped
                line("任务中断 · $reason")
                if (scope != record.scope) notice = "任务中断 · $reason"
            } catch (e: Exception) { notice = "无法保存任务中断状态" }
        }
    }

    private fun execute(
        task: String, mode: TaskMode, document: Uri?, documentName: String, expectedGuiText: String = "",
        newConversation: Boolean = false, interrupted: StudioTaskRecord? = null,
        shizukuDocument: ShizukuTextSelection? = null, onProjectCreated: () -> Unit,
    ) {
        val providerSettings = settings ?: return
        val taskScope = projectTaskScope(mode, providerSettings)
        val execution = taskScope?.let { scope ->
            val record = interrupted?.copy(restarted = true)
                ?: savedTask?.forNext(redactTaskText(task), scope, newConversation || mode == TaskMode.NEW_PROJECT)
                ?: StudioTaskRecord(scope, redactTaskText(task))
            StudioTaskExecution(taskStore, record)
        }
        val approvals = approvalMode
        val protectWrites = approvals != ApprovalMode.FULL
        val selected = externalProject.apk
        val workspaceUri = externalProject.workspaceUri
        val scope = when (mode) {
            TaskMode.CODE -> "应用私有工作区"
            TaskMode.PROJECT -> externalProject.name
            TaskMode.NEW_PROJECT -> externalProject.workspaceName
            TaskMode.DOCUMENT, TaskMode.DATABASE -> documentName.ifBlank { "所选文件" }
            TaskMode.GUI -> selected?.applicationId.orEmpty()
            TaskMode.DEVICE -> ""
        }
        launchTask(task, mode, execution, resuming = interrupted != null) {
            val gui = if (mode == TaskMode.GUI) GuiVerifier(this@CodingActivity, protectDangerous = protectWrites) { externalProject.apk } else null
            var observedUi = false
            var sqlite: SelectedSqlite? = null
            try {
                val approvedLabel = when {
                    gui != null && approvals != ApprovalMode.FULL -> requestApproval(StudioApprovalPrompt(
                        title = if (approvals == ApprovalMode.REQUEST) "发送任务并验收界面？" else "开始界面验收？",
                        message = if (expectedGuiText.isBlank()) "AAH 将打开目标应用，并将可见控件发送给模型。"
                            else "可授权点击一个控件一次。最终将在目标窗口核验「$expectedGuiText」。",
                        details = modelApprovalDetails(providerSettings) + "目标应用  ${requireNotNull(selected).applicationId}",
                        acceptsClickLabel = expectedGuiText.isNotBlank(),
                    ))
                    approvals == ApprovalMode.REQUEST -> requestApproval(StudioApprovalPrompt(
                        title = if (interrupted != null) "恢复中断的任务？" else "发送任务给模型？",
                        message = if (execution?.record?.modelHistory()?.isNotEmpty() == true) {
                            "本次任务和同一会话的上下文会发送给该模型。"
                        } else "任务指令和经批准用于本次任务的工具结果会发送给该模型。",
                        details = modelApprovalDetails(providerSettings),
                    ))
                    else -> null
                }
                if (gui != null) {
                    awaitApprovalWindowFocus()
                    gui.start(requireNotNull(selected))
                }
                if (execution != null && (interrupted != null || execution.record.history.isNotEmpty())) {
                    execution.record.scope.target?.let { target ->
                        val tree = AndroidProjectTree(this@CodingActivity, Uri.parse(target))
                        if (mode == TaskMode.NEW_PROJECT) tree.checkWorkspaceAccess() else tree.checkAccess()
                    }
                }
                val tools = when (mode) {
                    TaskMode.GUI -> object : SampleTools {
                        override suspend fun launchTarget() = requireNotNull(gui).launch()
                        override suspend fun observeUi() = requireNotNull(gui).observe().also { observedUi = true }
                        override suspend fun clickUi(snapshot: String, label: String) = requireNotNull(gui).click(snapshot, label)
                        override suspend fun waitUi(text: String) = requireNotNull(gui).waitForText(text)
                    }
                    TaskMode.PROJECT -> projectTools(protectFileClearing = protectWrites, task = requireNotNull(execution).record)
                    TaskMode.NEW_PROJECT -> newProjectTools(requireNotNull(workspaceUri) { "请先选择工作区" }, protectWrites, requireNotNull(execution).record, onProjectCreated)
                    TaskMode.DOCUMENT -> if (shizukuDocument != null) SelectedDocument.fromText(shizukuDocument.text, ::line)
                        else SelectedDocument(contentResolver, requireNotNull(document), ::line)
                    TaskMode.DATABASE -> SelectedSqlite(this@CodingActivity, requireNotNull(document)).also { sqlite = it }
                    TaskMode.DEVICE -> TabletTools(this@CodingActivity, ::line)
                    TaskMode.CODE -> CodingWorkspace(this@CodingActivity, directory, protectFileClearing = protectWrites, report = ::line)
                }
                val work = if (mode == TaskMode.CODE) directory else File(filesDir, "device-session").apply { mkdirs() }
                val guiScope = when {
                    gui == null -> null
                    expectedGuiText.isBlank() -> ""
                    approvals == ApprovalMode.FULL -> null
                    else -> approvedLabel.orEmpty()
                }
                val modelTask = when {
                    interrupted != null -> "Continue the unfinished user task after the Android app restarted. " +
                        "Earlier tool results are from before the interruption. Recheck relevant files before changing them."
                    gui != null && expectedGuiText.isNotBlank() -> "$task\n最终界面必须显示以下完整文字：${JsonPrimitive(expectedGuiText)}"
                    else -> task
                }
                val scripts = approvals == ApprovalMode.FULL
                val allowed = EngineSession.toolNames(mode, guiScope, enableProjectScripts = scripts)
                CodexProvider(providerSettings, allowed, mode, onError = ::line).use { provider ->
                    provider.start()
                    val result = EngineSession(this@CodingActivity).run(provider.endpoint, provider.token, tools,
                        work, ::line, task = modelTask, model = providerSettings.model, mode = mode,
                        allowTransportContinuation = provider::canContinueAfterTransportFailure,
                        approvedGuiLabel = guiScope,
                        enableProjectScripts = scripts,
                        restoredItems = execution?.record?.modelHistory().orEmpty(),
                        onToolResult = { name, args, result -> execution?.toolResult(name, args, result) },
                        authorizeTool = { name, args ->
                            authorizeModelTool(approvals, name, args, scope, gui != null, approvedLabel)
                            execution?.beforeTool(name)
                        })
                    check(result.status == "completed") {
                        provider.lastFailure?.detail ?: result.message.ifBlank { "Codex 回合" + result.status }
                    }
                    if (gui != null) {
                        if (expectedGuiText.isNotBlank()) {
                            gui.verifyFinalText(expectedGuiText)
                            line("已核验最终界面文字「$expectedGuiText」")
                        } else {
                            check(observedUi) { "本次任务未观察到目标应用的界面" }
                            line("已观察目标应用界面")
                        }
                    }
                    if (tools is SelectedDocument) check(tools.hasReadContent) { "没有成功读取所选文件" }
                    if (tools is SelectedSqlite) check(tools.hasReadContent) { "没有成功读取所选数据库" }
                    if (tools is AndroidProjectTools) {
                        if (mode == TaskMode.NEW_PROJECT) {
                            check(tools.hasCreatedProject) { "模型未创建工程" }
                            check(tools.lastBuildSucceeded == true) { "新工程尚未构建成功，可打开工程查看并重新构建" }
                        } else {
                            check(tools.lastBuildSucceeded != false) { "工程构建失败，详见 build_apk 回执" }
                        }
                    }
                    if (execution != null) {
                        val completedScope = if (mode == TaskMode.NEW_PROJECT) {
                            projectTaskScope(TaskMode.PROJECT, providerSettings) ?: execution.record.scope
                        } else execution.record.scope
                        execution.complete(result.message, completedScope)
                    }
                    if (result.message.isNotBlank()) {
                        line(result.message)
                        withContext(Dispatchers.Main.immediate) {
                            latestReply = displayText(result.message)
                            sessionSummary.edit().putString("reply", latestReply).apply()
                        }
                    }
                    val outcome = if (gui != null && expectedGuiText.isBlank()) "界面观察结束" else "任务完成"
                    line("$outcome · 模型请求 " + provider.requestCount + " 次")
                }
            } finally { sqlite?.close(); gui?.stop() }
        }
    }

    private suspend fun authorizeModelTool(
        mode: ApprovalMode, name: String, args: JsonObject, scope: String, gui: Boolean, approvedLabel: String?,
    ) {
        val decision = ToolApprovalPolicy.evaluate(mode, name, args)
        if (decision == ApprovalDecision.DENY) throw ToolApprovalDenied("当前审批模式拦截了此操作")
        if (gui && mode != ApprovalMode.FULL) {
            val granted = when (name) {
                "launch_target", "observe_ui" -> args.isEmpty()
                "wait_ui_text" -> approvedLabel != null && args.keys == setOf("text")
                "click_ui" -> approvedLabel != null && args.keys == setOf("snapshot", "label") &&
                    args.approvalString("label") == approvedLabel
                else -> false
            }
            if (!granted) throw ToolApprovalDenied("此操作超出本次界面验收的批准范围")
        } else if (decision == ApprovalDecision.ASK) {
            requestApproval(modelToolApproval(name, args, scope))
            if (name == "open_display_settings") awaitApprovalWindowFocus()
        }
    }

    private fun modelApprovalDetails(provider: ProviderSettings) = listOf(
        "模型  ${approvalDetail(provider.model)}",
        "服务  ${approvalDetail(provider.responsesUrl.host)}",
    )

    private fun modelToolApproval(name: String, args: JsonObject, scope: String): StudioApprovalPrompt {
        val action = when (name) {
            "read_source" -> "读取工作区源码"
            "patch_source", "replace_in_file" -> "修改源码"
            "write_file" -> "写入文件"
            "list_files", "list_project_files" -> "列出工程文件"
            "read_file", "read_project_lines" -> "读取工程文件"
            "search_project" -> "搜索工程内容"
            "git_status" -> "读取 Git 工作区状态"
            "create_directory" -> "创建工程目录"
            "create_project" -> "新建 Android 工程"
            "initialize_project" -> "初始化 Android 工程"
            "compile_test" -> "编译并运行测试"
            "build_apk" -> "构建 APK 并运行测试"
            "read_document" -> "读取所选文件"
            "list_database_tables" -> "向模型提供数据库表名"
            "read_database_rows" -> "向模型提供表中记录"
            "count_database_rows" -> "向模型提供记录数"
            "find_document_text" -> "搜索所选文件"
            "open_display_settings" -> "打开系统显示设置"
            else -> name
        }
        val details = buildList {
            fun addDetail(label: String, value: String?) {
                value?.let(::approvalDetail)?.takeIf { it.isNotBlank() }?.let { add("$label  $it") }
            }
            addDetail("范围", scope)
            when (name) {
                "read_file", "read_project_lines", "write_file", "replace_in_file", "create_directory" ->
                    addDetail("路径", args.approvalString("path"))
                "list_project_files" -> addDetail("目录", args.approvalString("directory"))
                "create_project", "initialize_project" -> {
                    addDetail("目录", args.approvalString("directory_name"))
                    addDetail("包名", args.approvalString("application_id"))
                }
                "read_document" -> addDetail("页码", args["page"]?.toString())
                "read_database_rows", "count_database_rows" -> addDetail("数据表", args.approvalString("table"))
                "find_document_text", "search_project" -> addDetail("搜索", args.approvalString("query"))
            }
            fun preview(label: String, key: String) {
                val value = args.approvalString(key) ?: return
                val shown = approvalDetail(value.take(500))
                add("$label（${value.length} 字符）  " +
                    if (value.isBlank()) "空白" else shown + if (value.length > shown.length) "…" else "")
            }
            when (name) {
                "write_file" -> preview("写入", "content")
                "replace_in_file", "patch_source" -> {
                    preview("原文", "old_text")
                    preview("替换为", "new_text")
                }
            }
        }
        return StudioApprovalPrompt("允许$action？", "本次批准适用于当前工具调用。", details)
    }

    private fun JsonObject.approvalString(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun approvalDetail(value: String) = displayText(value.filterNot {
        it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()
    }).take(160)

    private fun approvalActivityResumed() = !isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private suspend fun requestApproval(prompt: StudioApprovalPrompt): String? = withContext(Dispatchers.Main.immediate) {
        if (!approvalActivityResumed()) throw ToolApprovalDenied("请返回 AAH 前台批准操作")
        check(pendingApproval == null) { "已有操作正在等待审批" }
        val request = PendingApproval(prompt, CompletableDeferred())
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                request.answer.completeExceptionally(ToolApprovalDenied("已离开 AAH，审批结束"))
            }
        }
        lifecycle.addObserver(observer)
        pendingApproval = request
        try {
            val answer = withTimeoutOrNull(90_000L) { request.answer.await() }
                ?: throw ToolApprovalDenied("等待审批超时")
            answer.takeIf { it.isNotBlank() }
        } finally {
            lifecycle.removeObserver(observer)
            pendingApproval = null
        }
    }

    private suspend fun awaitApprovalWindowFocus() = withContext(Dispatchers.Main.immediate) {
        val focused = withTimeoutOrNull(1_500L) {
            while (approvalActivityResumed() && !hasWindowFocus()) delay(16L)
            approvalActivityResumed() && hasWindowFocus()
        } == true
        if (!focused) throw ToolApprovalDenied("请返回 AAH 前台继续操作")
    }

    private fun rememberTaskScope(mode: TaskMode) {
        latestMode = mode
        latestProjectUri = if (mode == TaskMode.PROJECT || mode == TaskMode.GUI) externalProject.uri?.toString() else null
        sessionSummary.edit().putString("mode", mode.name).putString("project", latestProjectUri).apply()
    }

    private fun cancelTask() {
        try {
            activeTask?.finish(StudioTaskStatus.CANCELLED)
        } catch (e: Exception) {
            notice = "无法保存任务取消状态"
        } finally {
            job?.cancel()
            gradleWorker.discardPendingBuild()
        }
    }

    private fun launchTask(
        title: String, mode: TaskMode, execution: StudioTaskExecution? = null,
        resuming: Boolean = false, action: suspend () -> Unit,
    ) {
        if (running || recoveringGradleResult) return
        if (!processTaskOwner.compareAndSet(null, this)) {
            notice = "已有任务正在运行"
            return
        }
        running = true
        notice = ""
        if (!resuming) output = ""
        latestTitle = displayText(title)
        latestReply = ""
        rememberTaskScope(mode)
        sessionSummary.edit().putString("title", latestTitle).remove("reply").apply()
        activeTask = execution
        job = lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    execution?.start()
                    if (resuming) {
                        line("正在恢复上次中断的任务")
                    } else {
                        synchronized(monitor) { logFile.writeText("") }
                        line(title)
                    }
                    action()
                }
            } catch (cancelled: CancellationException) {
                line(if (execution?.record?.status == StudioTaskStatus.RUNNING) "任务中断" else "任务已取消")
                throw cancelled
            } catch (denied: ToolApprovalDenied) {
                execution?.finish(StudioTaskStatus.CANCELLED)
                line("任务未获批准 · " + denied.message.orEmpty())
            } catch (e: Exception) {
                execution?.finish(StudioTaskStatus.FAILED)
                line("任务失败 · " + (e.message ?: e.javaClass.simpleName).take(260))
            } finally {
                if (execution != null) savedTask = execution.record
                activeTask = null
                running = false
            }
        }.also { task -> task.invokeOnCompletion { processTaskOwner.compareAndSet(this, null) } }
    }

    private fun displayText(text: String) = redactTaskText(text).take(12_000)

    private fun line(text: String) {
        val safe = displayText(text)
        // Only stage names go to logcat. User instructions and model text stay in the app.
        if (safe.startsWith("Codex ") || safe.startsWith("任务完成 ·") || safe.startsWith("已执行 "))
            Log.i("AAH-Codex", safe.take(150))
        synchronized(monitor) { if (logFile.length() < 64_000) logFile.appendText(safe + "\n") }
        runOnUiThread { output = (output + safe + "\n").takeLast(32_000) }
    }
}
