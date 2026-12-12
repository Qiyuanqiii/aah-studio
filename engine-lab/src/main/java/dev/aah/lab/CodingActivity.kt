package dev.aah.lab

import android.Manifest
import android.os.Bundle
import android.net.Uri
import android.util.Log
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import java.io.File
import kotlinx.coroutines.*

private enum class StudioPanel { TASKS, LIBRARY }

open class CodingActivity : ComponentActivity() {
    private companion object {
        const val PENDING_GRADLE_BUILD = "pending-gradle-build"
    }
    private val queue by lazy { StudioQueue.get(this) }
    private var center by mutableStateOf<String?>(null)
    private val notifyPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private var recoveringGradleResult by mutableStateOf(false)
    private var output by mutableStateOf("")
    private var lastTrace = ""
    private var latestTitle by mutableStateOf("")
    private var latestReply by mutableStateOf("")
    private var latestMode by mutableStateOf<TaskMode?>(null)
    private var latestProjectUri by mutableStateOf<String?>(null)
    private val sessionSummary by lazy { getSharedPreferences("studio-last-task", MODE_PRIVATE) }
    private val taskStore get() = queue.store
    private var savedTask by mutableStateOf<StudioTaskRecord?>(null)
    private val vault by lazy { ModelVault(this) }
    private val directory by lazy { File(filesDir, "workspace") }
    private val logFile by lazy { File(filesDir, "last-task.txt") }
    private var settings by mutableStateOf<ProviderSettings?>(null)
    private val approvalPreferences by lazy { getSharedPreferences("studio-approval", MODE_PRIVATE) }
    private var approvalMode by mutableStateOf(ApprovalMode.REQUEST)
    private var pendingApproval by mutableStateOf<PendingApproval?>(null)
    private var notice by mutableStateOf("")
    private val monitor = Any()
    private val externalProject get() = queue.project
    private val changeJournal by lazy { ProjectChangeJournal(File(filesDir, "project-changes")) }
    internal val gradleWorker = GradleWorkerClient(this, ::recoverGradleResult)
    internal val installation = ProjectInstallation(this)
    private val interactions get() = queue.interactions
    private val extensionVault by lazy { StudioExtensionVault(this) }
    private var extensionSettings by mutableStateOf(StudioExtensionSettings())
    private val calendarPermissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
    private var calendarPermissionReply: CompletableDeferred<Boolean>? = null
    private val calendarPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        calendarPermissionReply?.complete(hasCalendarPermissions())
    }

    private data class PendingApproval(val prompt: StudioApprovalPrompt, val answer: CompletableDeferred<String>)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gradleWorker.restorePendingBuild(savedInstanceState?.getBundle(PENDING_GRADLE_BUILD))
        center = intent.getStringExtra(OPEN_STUDIO_TASK)
        queue.attach(this)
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
                lastTrace = record.takeLast(32_000)
                output = lastTrace
                latestTitle = sessionSummary.getString("title", null) ?: record.lineSequence().firstOrNull().orEmpty()
                latestReply = sessionSummary.getString("reply", null).orEmpty()
                latestMode = TaskMode.entries.firstOrNull { it.name == sessionSummary.getString("mode", null) }?.conversationMode
                latestProjectUri = sessionSummary.getString("project", null)
            }
        } catch (e: Exception) { notice = e.message ?: "无法读取本地设置" }
        try { extensionSettings = extensionVault.load() }
        catch (e: Exception) { notice = e.message ?: "无法读取联网工具设置" }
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
                } else if (record.scope.mode == TaskMode.PROJECT && record.scope.target == externalProject.uri?.toString() &&
                    (latestMode == null || latestMode == TaskMode.PROJECT)) {
                    showSavedProjectSession(record)
                } else if (record.status == StudioTaskStatus.COMPLETED && latestTitle == displayText(record.task)) {
                    latestReply = displayText(record.reply().orEmpty())
                }
            }
        } catch (e: Exception) { notice = "无法读取任务恢复记录" }
        val hasInterruptedTask = savedTask?.status == StudioTaskStatus.RUNNING
        setContent {
            StudioTheme {
                var page by rememberSaveable { mutableStateOf(if (hasInterruptedTask) StudioPage.SESSION else StudioPage.HOME) }
                val wide = LocalConfiguration.current.screenWidthDp >= 600
                var deskTab by rememberSaveable { mutableStateOf(DeskTab.SESSION) }
                var drafting by rememberSaveable { mutableStateOf(false) }
                val project = externalProject
                val defaultMode = if (project.uri == null) TaskMode.CODE else TaskMode.PROJECT
                var mode by rememberSaveable { mutableStateOf(
                    when {
                        hasInterruptedTask && savedTask?.scope?.mode == TaskMode.NEW_PROJECT -> TaskMode.NEW_PROJECT
                        latestMode == TaskMode.CODE -> TaskMode.CODE
                        else -> defaultMode
                    }
                ) }
                LaunchedEffect(latestMode) {
                    if (hasInterruptedTask && mode == TaskMode.NEW_PROJECT && latestMode == TaskMode.PROJECT) {
                        mode = TaskMode.PROJECT
                    }
                }
                var forgetWorkspace by rememberSaveable { mutableStateOf<Boolean?>(null) }
                var submitAfterSettings by rememberSaveable { mutableStateOf(false) }
                var task by rememberSaveable { mutableStateOf("") }
                var database by rememberSaveable { mutableStateOf<Uri?>(null) }
                var previewDatabase by rememberSaveable { mutableStateOf(false) }
                var editScript by rememberSaveable { mutableStateOf(false) }
                var reviewingChanges by rememberSaveable { mutableStateOf(false) }
                var reviewId by rememberSaveable { mutableStateOf<String?>(null) }
                var fileRevision by remember { mutableIntStateOf(0) }
                var openingSession by remember { mutableStateOf(false) }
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
                val documentName = shizukuDocument?.path?.substringAfterLast('/') ?: selectedName(document, "所选文件")
                val databaseName = selectedName(database, "所选数据库")
                val attachments = StudioTurnAttachments(document, documentName, shizukuDocument, database, databaseName)
                fun clearAttachments() {
                    document = null
                    shizukuDocument = null
                    database = null
                }
                var editSettings by rememberSaveable { mutableStateOf(false) }
                var editFiles by rememberSaveable { mutableStateOf(false) }
                var editorPath by rememberSaveable { mutableStateOf<String?>(null) }
                val scope = rememberCoroutineScope()
                val buildScreenshot = rememberBuildScreenshot(project.apk)
                var showArtifactActions by rememberSaveable(project.apk?.file?.name) { mutableStateOf(false) }
                var showConversationHistory by rememberSaveable { mutableStateOf(false) }
                var showGradleJobs by rememberSaveable { mutableStateOf(false) }
                var showDelivery by rememberSaveable { mutableStateOf(false) }
                var showExtensionSettings by rememberSaveable { mutableStateOf(false) }
                val agentPrompt by interactions.pending.collectAsState()
                val activeTask by queue.active.collectAsState()
                val records by queue.records.collectAsState()
                val liveRecord = records.firstOrNull { it.changeId == savedTask?.changeId }
                val running = liveRecord?.phase?.let { it.busy || it == RunPhase.QUEUED ||
                    it == RunPhase.WAITING && activeTask?.record?.changeId == liveRecord.changeId } == true && !drafting
                val queueError by queue.error.collectAsState()
                LaunchedEffect(queueError) {
                    if (queueError.isNotEmpty()) { notice = queueError; queue.error.value = "" }
                }
                LaunchedEffect(liveRecord) {
                    if (liveRecord != null && liveRecord.run != null) {
                        showSavedProjectSession(liveRecord)
                        if (mode == TaskMode.NEW_PROJECT && liveRecord.scope.mode == TaskMode.PROJECT) mode = TaskMode.PROJECT
                    }
                }
                fun cancelTask() { (if (agentPrompt != null) activeTask?.record else liveRecord)?.let { queue.cancel(it.changeId) } }
                var libraryPage by rememberSaveable { mutableStateOf<String?>(null) }
                val panel = center?.let { StudioPanel.TASKS to it } ?: libraryPage?.let { StudioPanel.LIBRARY to it }
                fun openCenter() { center = "" }
                fun openLibrary() { libraryPage = "" }
                val modeScope = settings?.let { projectTaskScope(mode, it) }
                val visibleRecord = (liveRecord ?: savedTask)?.takeIf { it.scope == modeScope && !drafting }
                LaunchedEffect(agentPrompt?.id) {
                    if (agentPrompt != null) {
                        center = null
                        libraryPage = null
                        page = StudioPage.SESSION
                        deskTab = DeskTab.SESSION
                    }
                }
                val focus = LocalFocusManager.current
                val keyboard = LocalSoftwareKeyboardController.current
                fun openArtifactActions() {
                    if (project.apk == null) return
                    focus.clearFocus()
                    keyboard?.hide()
                    showArtifactActions = true
                }
                var selectingDirectory by remember { mutableStateOf(false) }
                val controlsEnabled = !recoveringGradleResult && !selectingDirectory && !openingSession
                fun selectDirectory(uri: Uri?, workspace: Boolean, create: Boolean = false) {
                    if (uri == null) return
                    selectingDirectory = true
                    scope.launch {
                        try {
                            if (workspace) project.selectWorkspace(uri) else project.select(uri)
                            if (!workspace) {
                                val taskScope = settings?.let { projectTaskScope(TaskMode.PROJECT, it) }
                                val record = withContext(Dispatchers.IO) { taskScope?.let { taskStore.load(it) } }
                                if (record != null) showSavedProjectSession(record) else savedTask = null
                            }
                            if (!workspace || create) {
                                mode = if (create) TaskMode.NEW_PROJECT else TaskMode.PROJECT
                                drafting = false
                                page = StudioPage.SESSION
                                deskTab = DeskTab.SESSION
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
                val createWorkspace = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                    selectDirectory(uri, workspace = true, create = true)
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
                    if (target != null && built != null) scope.launch {
                        try { withContext(Dispatchers.IO) { project.export(target, built) }; notice = "已导出 APK" }
                        catch (failure: Exception) { notice = "导出失败 · ${failure.message}" }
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

                fun beginProject() {
                    if (project.workspaceUri == null) createWorkspace.launch(null)
                    else showMode(TaskMode.NEW_PROJECT)
                }

                fun submit() {
                    val instruction = task.trim()
                    if (!controlsEnabled || instruction.isEmpty()) return
                    page = StudioPage.SESSION
                    when {
                        mode == TaskMode.PROJECT && project.uri == null -> chooseTree.launch(null)
                        mode == TaskMode.NEW_PROJECT && project.workspaceUri == null -> chooseWorkspace.launch(null)
                        settings == null -> {
                            submitAfterSettings = true
                            editSettings = true
                        }
                        else -> if (enqueue(instruction, mode, RunKind.MODEL, attachments, drafting)) {
                            drafting = false
                            task = ""
                            clearAttachments()
                        }
                    }
                }

                fun newConversation(scope: TaskMode = defaultMode) {
                    showMode(scope)
                    task = ""
                    clearAttachments()
                    drafting = true
                }

                fun restoreSession(record: StudioTaskRecord) {
                    showSavedProjectSession(record)
                    drafting = false
                    task = ""
                    clearAttachments()
                    showConversationHistory = false
                    mode = record.scope.mode
                    page = StudioPage.SESSION
                    deskTab = DeskTab.SESSION
                }

                fun selectSession(id: String) {
                    val target = modeScope ?: return
                    if (!controlsEnabled) return
                    openingSession = true
                    scope.launch {
                        try {
                            val record = withContext(Dispatchers.IO) { taskStore.select(target, id) }
                            if (record != null) restoreSession(record) else notice = "该会话已不可用"
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            notice = error.message ?: "无法打开会话"
                        } finally {
                            openingSession = false
                        }
                    }
                }

                fun prepareUiCheck() {
                    showArtifactActions = false
                    showMode(TaskMode.PROJECT)
                    if (task.isBlank()) task = "验收本工程已安装的应用，读取并概括可见控件。"
                }

                val resourceActions = buildList {
                    if (mode != TaskMode.PROJECT && project.uri != null) {
                        add(StudioProjectAction(StudioSymbol.Folder, "使用当前工程", true) { showMode(TaskMode.PROJECT) })
                    }
                    add(StudioProjectAction(StudioSymbol.FolderOpen, "打开工程目录", true) { chooseTree.launch(project.uri) })
                    add(StudioProjectAction(StudioSymbol.Plus, "新建 Android 工程", true, run = ::beginProject))
                    add(StudioProjectAction(StudioSymbol.File, if (attachments.hasDocument) "更换文件" else "添加文件", true, run = ::chooseDocument))
                    add(StudioProjectAction(StudioSymbol.Database, if (database == null) "添加 SQLite 数据库" else "更换 SQLite 数据库", true, run = ::chooseDatabase))
                    add(StudioProjectAction(StudioSymbol.FolderOpen, "Shizuku 文件", true) { showShizukuFiles = true })
                    add(StudioProjectAction(StudioSymbol.Settings, "无障碍设置", true) {
                        try { startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        catch (_: android.content.ActivityNotFoundException) { notice = "无法打开无障碍设置" }
                    })
                    if (mode != TaskMode.CODE) {
                        add(StudioProjectAction(StudioSymbol.Brackets, "私有工作区", true) { showMode(TaskMode.CODE) })
                    }
                }
                val attachmentChips: @Composable () -> Unit = {
                    if (!attachments.isEmpty) StudioToolRow {
                        if (attachments.hasDocument) StudioAttachmentChip(documentName, StudioSymbol.File, controlsEnabled, remove = {
                            document = null
                            shizukuDocument = null
                        })
                        if (database != null) StudioAttachmentChip(databaseName, StudioSymbol.Database, controlsEnabled,
                            open = { previewDatabase = true }, remove = { database = null })
                    }
                }

                fun localBuild() {
                    if (!controlsEnabled || project.uri == null) return
                    showMode(TaskMode.PROJECT)
                    drafting = false
                    enqueue("本机构建 APK · " + project.name, TaskMode.PROJECT, RunKind.BUILD)
                }

                fun install() {
                    if (packageManager.canRequestPackageInstalls()) showInstaller()
                    else allowInstall.launch(Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + packageName)))
                }
                fun export() { project.apk?.let { saveApk.launch(it.applicationId + "-debug.apk") } }
                fun openSettings() { submitAfterSettings = false; editSettings = true }
                fun openProjectFile(path: String?) {
                    mode = TaskMode.PROJECT
                    editorPath = path
                    editFiles = true
                }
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
                val deliveryTitle = if (visibleRecord != null && visibleRecord.deliveryChangeId == visibleRecord.changeId &&
                    latestTitle == displayText(visibleRecord.task)) "任务交付" else "会话最近交付"
                val conversationActions = buildList {
                    fun action(icon: StudioSymbol, label: String, enabled: Boolean = true, run: () -> Unit) {
                        add(StudioProjectAction(icon, label, enabled && controlsEnabled, run = run))
                    }
                    action(StudioSymbol.History, "任务中心", run = ::openCenter)
                    action(StudioSymbol.Layers, "作品库", run = ::openLibrary)
                    if (!wide) action(StudioSymbol.Edit, "新会话") { newConversation(mode) }
                    when (mode) {
                        TaskMode.PROJECT -> if (project.uri != null) {
                            if (!wide) {
                                action(StudioSymbol.Files, "工程文件") { openProjectFile(null) }
                                action(StudioSymbol.Build, "构建 APK", run = ::localBuild)
                            }
                            action(StudioSymbol.Git, "变更审阅") { reviewingChanges = true }
                            if (visibleRecord?.delivery != null) action(StudioSymbol.Files, deliveryTitle) { showDelivery = true }
                            action(StudioSymbol.History, "工程会话", settings != null) { showConversationHistory = true }
                            if (gradleWorker.supportsJobs()) action(StudioSymbol.Build, "Gradle 作业") { showGradleJobs = true }
                        }
                        TaskMode.NEW_PROJECT -> {
                            action(StudioSymbol.Workspace, if (project.workspaceUri == null) "选择工作区" else "更换工作区") {
                                chooseWorkspace.launch(project.workspaceUri)
                            }
                            if (wide && project.workspaceUri != null) action(StudioSymbol.Unlink, "移除工作区授权") { forgetWorkspace = true }
                        }
                        TaskMode.CODE -> {
                            action(StudioSymbol.History, "本机会话", settings != null) { showConversationHistory = true }
                            action(StudioSymbol.Files, "工程文件") { editFiles = true }
                            action(StudioSymbol.Play, "编译测试") { drafting = false; enqueue("本机编译测试", TaskMode.CODE, RunKind.TEST) }
                        }
                        else -> Unit
                    }
                    if (approvalMode == ApprovalMode.FULL && (mode == TaskMode.CODE ||
                        (mode == TaskMode.PROJECT && project.uri != null))) {
                        action(StudioSymbol.Terminal, "运行工程脚本", activeTask == null) { editScript = true }
                    }
                    resourceActions.forEachIndexed { index, item -> add(item.copy(startsGroup = index == 0)) }
                }
                val canSend = task.isNotBlank()
                val currentProject = project.uri?.toString()
                val projectMode = mode == TaskMode.PROJECT
                val sameScope = when {
                    liveRecord?.run?.kind == RunKind.MODEL && modeScope != liveRecord.scope -> false
                    latestMode == null -> projectMode && currentProject != null && latestTitle == "本机构建 APK · " + project.name
                    latestProjectUri != null -> projectMode && latestProjectUri == currentProject
                    else -> latestMode == mode
                }
                val title = if (sameScope) latestTitle else ""
                val showRecord = sameScope && !drafting
                val displayedRecord = visibleRecord?.takeIf { showRecord && title == displayText(it.task) }
                val recent = key(modeScope) {
                    produceState(emptyList<StudioTaskSummary>(), wide, modeScope, savedTask?.changeId, running) {
                        if (wide && modeScope != null && !running) {
                            try {
                                value = withContext(Dispatchers.IO) { taskStore.recent(modeScope) }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (error: Exception) {
                                notice = error.message ?: "无法读取会话"
                            }
                        }
                    }.value
                }
                val session: @Composable () -> Unit = {
                    StudioSession(
                        mode, project, if (showRecord) title else "",
                        if (showRecord) output else "", if (showRecord) latestReply else "",
                        running, task, { task = it }, controlsEnabled, canSend, settings?.model.orEmpty(),
                        resources = conversationActions, attachments = attachmentChips, onSettings = ::openSettings,
                        onRun = ::submit, onCancel = ::cancelTask,
                        onArtifact = { if (wide) deskTab = DeskTab.BUILD else openArtifactActions() },
                        onSource = ::openProjectFile, record = displayedRecord, journal = changeJournal,
                        revision = fileRevision, wide = wide, onReview = {
                            reviewId = displayedRecord?.changeId
                            reviewingChanges = true
                        },
                    ) {
                        if (displayedRecord != null) {
                            StudioAgentProgress(activeTask.takeIf { liveRecord == displayedRecord }, displayedRecord)
                        }
                    }
                }
                val panels = updateTransition(panel, "studio panels")
                Box(Modifier.fillMaxSize().studioActive(panel == null).drawWithContent {
                    // Keep the underlying scroll and editor state without redrawing it behind an opaque panel.
                    if (panels.currentState == null || panels.targetState == null) drawContent()
                }) {
                    if (wide) {
                        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                            StudioDeskFrame(
                                projectName = project.name.takeIf { project.uri != null }, taskTitle = title,
                                sessionInProject = projectMode, sessions = recent,
                                selectedId = displayedRecord?.sessionId ?: savedTask?.takeIf {
                                    drafting && it.scope == modeScope
                                }?.sessionId, onSelect = ::selectSession,
                                tab = deskTab, onTab = { deskTab = it },
                                onNew = { newConversation() }, onTasks = ::openCenter, onLibrary = ::openLibrary,
                                onOpen = { chooseTree.launch(project.uri) }, onSettings = ::openSettings,
                                canChangeProject = controlsEnabled, drafting = drafting,
                                onRestore = {
                                    drafting = false
                                    deskTab = DeskTab.SESSION
                                },
                            ) { displayedTab ->
                                when (displayedTab) {
                                    DeskTab.SESSION -> session()
                                    DeskTab.FILES -> key(editFiles) {
                                        DeskFiles(project, controlsEnabled, select = { chooseTree.launch(project.uri) },
                                            open = ::openProjectFile,
                                            forget = { forgetWorkspace = false })
                                    }
                                    DeskTab.BUILD -> DeskBuild(project, controlsEnabled, buildScreenshot,
                                        select = { chooseTree.launch(project.uri) }, build = ::localBuild,
                                        install = ::install, export = ::export, verify = ::prepareUiCheck)
                                }
                            }
                        }
                    } else StudioShell(page = page, onPage = { page = it },
                        projectName = project.name.takeIf { project.uri != null },
                        sessionTitle = project.name.takeIf { projectMode && project.uri != null && it.isNotBlank() }
                            ?: if (mode == TaskMode.NEW_PROJECT) "新建工程" else "AAH 助手",
                        artifactName = project.apk?.let { "已构建 APK · " + it.applicationId },
                        running = running, homeEnabled = controlsEnabled, homeText = task, onHomeText = { task = it },
                        onHomeSend = ::submit,
                        onContinue = {
                            when {
                                running -> page = StudioPage.SESSION
                                project.uri != null -> showMode(TaskMode.PROJECT)
                                else -> page = StudioPage.PROJECTS
                            }
                        },
                        resources = resourceActions, attachments = attachmentChips,
                        onSettings = ::openSettings,
                    ) { displayedPage ->
                        if (displayedPage == StudioPage.PROJECTS) {
                            StudioProjects(project = project, enabled = controlsEnabled, onTasks = ::openCenter, onLibrary = ::openLibrary,
                                openProject = { showMode(TaskMode.PROJECT) },
                                createProject = ::beginProject,
                                chooseProject = { chooseTree.launch(project.uri) },
                                chooseWorkspace = { chooseWorkspace.launch(project.workspaceUri) },
                                forget = { forgetWorkspace = it }, editor = { mode = TaskMode.PROJECT; editFiles = true },
                                build = ::localBuild, onArtifact = ::openArtifactActions,
                                privateWorkspace = { showMode(TaskMode.CODE) })
                        } else session()
                    }
                    SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 60.dp))
                    if (agentPrompt != null) StudioAgentPrompt(interactions,
                        Modifier.align(Alignment.BottomCenter).widthIn(max = 680.dp).fillMaxWidth()
                            .navigationBarsPadding().imePadding().padding(12.dp), onCancel = ::cancelTask)
                }
                if (showArtifactActions) project.apk?.let { artifact ->
                    StudioArtifactSheet(artifact, controlsEnabled, buildScreenshot, ::install, ::export,
                        verify = ::prepareUiCheck, dismiss = { showArtifactActions = false })
                }
                val projectScope = settings?.let { projectTaskScope(TaskMode.PROJECT, it) }
                if (showConversationHistory && modeScope != null) {
                    StudioProjectHistoryDialog(modeScope, taskStore, savedTask?.sessionId,
                        onSelect = ::restoreSession, onNew = {
                            showConversationHistory = false
                            newConversation(mode)
                        }, onClose = { showConversationHistory = false })
                }
                if (showGradleJobs && projectScope != null) {
                    val refs = (activeTask?.record ?: savedTask)?.takeIf { it.scope == projectScope }
                        ?.gradleJobs.orEmpty().filter { it.project == projectScope.target }
                    StudioGradleJobsDialog(refs, gradleWorker) { showGradleJobs = false }
                }
                if (showDelivery) visibleRecord?.delivery?.let { receipt ->
                    StudioDeliveryDialog(deliveryTitle, receipt, project.apk, openFile = { path ->
                        showDelivery = false
                        editorPath = path
                        editFiles = true
                    }, openArtifact = { showDelivery = false; openArtifactActions() },
                        openChanges = {
                            showDelivery = false
                            reviewId = visibleRecord.deliveryChangeId
                            reviewingChanges = true
                        },
                        openJobs = { showDelivery = false; showGradleJobs = true }, onClose = { showDelivery = false })
                }
                if (showShizukuFiles) ShizukuFilesDialog(lifecycle, onUseDocument = { snapshot ->
                    showShizukuFiles = false
                    document = null
                    shizukuDocument = snapshot
                }) { showShizukuFiles = false }
                if (previewDatabase) database?.let { DatabasePreview(it) { previewDatabase = false } }
                val reserved = activeTask?.record?.let { runningTask ->
                    if (mode == TaskMode.CODE) runningTask.scope.mode == TaskMode.CODE
                    else runningTask.target != null && runningTask.target == project.uri?.toString()
                } == true
                if (reviewingChanges) project.uri?.let { uri ->
                    ProjectChangesDialog(remember(uri) { AndroidProjectTree(applicationContext, uri) },
                        changeJournal, initialId = reviewId, writable = !reserved, onChanged = { project.rememberApk(null); fileRevision++ },
                        onClose = { reviewingChanges = false; reviewId = null })
                }
                if (editScript && !reserved && approvalMode == ApprovalMode.FULL) {
                    ProjectScriptDialog(run = { script, path ->
                        val tool = if (mode == TaskMode.PROJECT) AndroidProjectTools(this@CodingActivity, AndroidProjectTree(applicationContext, project.uri!!), ::line) {}
                            else CodingWorkspace(this@CodingActivity, directory, report = {})
                        tool.runScript(script, path)
                    }, close = { editScript = false })
                }
                forgetWorkspace?.let { workspace ->
                    AlertDialog(onDismissRequest = { forgetWorkspace = null }, title = { Text(if (workspace) "移除工作区授权？" else "移除工程授权？") },
                        text = { Text("工程源码会保留在原目录。关联的本地 APK 需要重新构建。") },
                        confirmButton = { TextButton(onClick = {
                            if (workspace) {
                                project.forgetWorkspace()
                                if (mode == TaskMode.NEW_PROJECT) mode = defaultMode
                            } else {
                                project.forget()
                                if (mode == TaskMode.PROJECT) mode = TaskMode.CODE
                            }
                            forgetWorkspace = null
                        }) { Text("移除授权") } },
                        dismissButton = { TextButton(onClick = { forgetWorkspace = null }) { Text("取消") } })
                }
                if (editSettings && pendingApproval == null) StudioSettings(settings, approvalMode, editable = !running, saveApproval = { value ->
                    if (!running) {
                        approvalPreferences.edit().putString("mode", value.name).apply()
                        approvalMode = value
                    }
                }, openExtensions = { showExtensionSettings = true }, dismiss = {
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
                if (showExtensionSettings && pendingApproval == null) StudioExtensionSettingsDialog(
                    extensionSettings, settings, editable = !running,
                    onSave = { value ->
                        extensionVault.save(value)
                        extensionSettings = value
                        showExtensionSettings = false
                    }, onClose = { showExtensionSettings = false },
                )
                if (editFiles) {
                    if (mode == TaskMode.PROJECT && project.uri != null) {
                        val tree = remember(project.uri) { AndroidProjectTree(this@CodingActivity, requireNotNull(project.uri)) }
                        ProjectEditor(tree, initialPath = editorPath, writable = !reserved, onSaved = { change ->
                            externalProject.rememberApk(null)
                            fileRevision++
                            line(change.summary)
                        }, onClose = { editFiles = false; editorPath = null })
                    } else {
                        val workspace = remember { CodingWorkspace(this@CodingActivity, directory) {} }
                        ProjectEditor(workspace, writable = !reserved, onClose = { editFiles = false })
                    }
                }
                StudioSwitch(panel, "studio panels", layered = true, transition = panels, keyOf = { it?.first },
                    order = { if (it == null) 0 else 1 }) { displayed ->
                    if (displayed == null) return@StudioSwitch
                    if (displayed.first == StudioPanel.TASKS) {
                        TaskCenter(queue, records, displayed.second, select = { center = it }, close = { center = null },
                            version = { libraryPage = it; center = null },
                            notifications = { notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS) },
                            open = { record ->
                                scope.launch {
                                    try {
                                        if (record.scope.mode == TaskMode.PROJECT && project.uri?.toString() != record.target)
                                            project.reopen(Uri.parse(record.target!!), record.run?.project ?: "Android 工程")
                                        if (record.run?.kind == RunKind.MODEL && settings?.let { projectTaskScope(record.scope.mode, it) } != record.scope)
                                            error("请先恢复原工程与模型配置")
                                        restoreSession(record)
                                        center = null
                                    } catch (e: Exception) { center = null; notice = e.message.orEmpty() }
                                }
                            })
                    } else {
                        StudioLibraryPage(queue, displayed.second, close = { libraryPage = null },
                            onTask = { libraryPage = null; center = it },
                            onProject = { original ->
                                libraryPage = null
                                val origin = original?.takeIf { record ->
                                    settings?.let { projectTaskScope(TaskMode.PROJECT, it) } == record.scope
                                }
                                if (origin != null) restoreSession(taskStore.load(origin.scope, origin.sessionId) ?: origin)
                                else newConversation(TaskMode.PROJECT)
                            })
                    }
                }
                pendingApproval?.let { request ->
                    StudioApprovalDialog(request.prompt,
                        onAllow = {
                            if (request === pendingApproval && approvalActivityResumed()) request.answer.complete(it.orEmpty())
                        },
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
        if (isFinishing && queue.active.value == null) gradleWorker.discardPendingBuild()
        super.onDestroy()
    }

    private fun recoverGradleResult(projectUri: Uri, result: ActivityResult, archive: File) {
        recoveringGradleResult = true
        lifecycleScope.launch {
            var unpublishedApk: ProjectApk? = null
            try {
                check(externalProject.uri == projectUri) { "所选工程已变更" }
                withContext(Dispatchers.IO) {
                    runInterruptible { AndroidProjectTree(applicationContext, projectUri).checkAccess() }
                    val (apk, diagnostics) = gradleWorker.readResult(result, ::line)
                    unpublishedApk = apk
                    val identity = inspectProjectArtifact(applicationContext, apk)
                    val input = if (archive.isFile) SourceInput.read(archive, listOf(
                        ModelVault(applicationContext).load()?.key.orEmpty(), StudioExtensionVault(applicationContext).load().mcpToken)) else null
                    check(externalProject.uri == projectUri) { "所选工程已变更" }
                    queue.library.saveApk(externalProject, null, input, apk, identity,
                        diagnostics.lineSequence().firstOrNull { it.startsWith("JUnit · ") })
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
                gradleWorker.releaseInput(archive)
                unpublishedApk?.file?.delete()
                recoveringGradleResult = false
            }
        }
    }


    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(OPEN_STUDIO_TASK)?.let { center = it }
    }

    override fun onPause() {
        interactions.detach()
        super.onPause()
    }

    private fun enqueue(
        title: String, mode: TaskMode, kind: RunKind,
        attachments: StudioTurnAttachments = StudioTurnAttachments(), newConversation: Boolean = false,
    ): Boolean {
        try {
            val model = settings.takeIf { kind == RunKind.MODEL }
            val scope = if (model != null) requireNotNull(projectTaskScope(mode, model)) else
                StudioTaskScope(mode, externalProject.uri?.toString()?.takeIf { mode == TaskMode.PROJECT }, "", "")
            val previous = if (model == null || newConversation || mode == TaskMode.NEW_PROJECT) null
                else savedTask?.takeIf { it.scope == scope }?.let { taskStore.load(scope, it.sessionId) }
                    ?: taskStore.load(scope)
            val text = redactTaskText(title, model?.key.orEmpty())
            val record = previous?.forNext(text, scope, previous.status == StudioTaskStatus.RUNNING) ?: StudioTaskRecord(scope, text)
            val name = when (mode) {
                TaskMode.PROJECT -> externalProject.name
                TaskMode.NEW_PROJECT -> externalProject.workspaceName
                else -> "Kotlin / Java 工作区"
            }
            val limits = getSharedPreferences("studio-budget", MODE_PRIVATE)
            val run = StudioRun(kind, name, approvalMode, limits.getInt("requests", 48),
                limits.getInt("minutes", 30), limits.getInt("repairs", 3))
            savedTask = queue.submit(record.copy(run = run, hasTurnAttachments = !attachments.isEmpty), attachments)
            showSavedProjectSession(savedTask!!)
            return true
        } catch (e: Exception) {
            notice = "无法提交任务 · ${e.message}"
            return false
        }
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

    private fun showSavedProjectSession(record: StudioTaskRecord) {
        val savedLog = sessionSummary.getString("log-change", null)
        val legacyLog = savedLog == null && latestProjectUri == record.scope.target && latestTitle == displayText(record.task)
        output = record.run?.let { it.log + (record.endNote ?: it.reason) } ?: if (record.changeId == savedLog || legacyLog) lastTrace else ""
        savedTask = record
        latestTitle = displayText(record.task)
        latestReply = if (record.status == StudioTaskStatus.COMPLETED) displayText(record.reply().orEmpty()) else ""
        latestMode = record.scope.mode
        latestProjectUri = record.scope.target
    }

    private fun hasCalendarPermissions() =
        calendarPermissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @Composable
    private fun selectedName(uri: Uri?, fallback: String): String = key(uri) {
        val name by produceState(fallback) {
            if (uri != null) value = withContext(Dispatchers.IO) {
                try { SelectedDocument.displayName(contentResolver, uri) }
                catch (_: RuntimeException) { fallback }
            }
        }
        name
    }

    internal suspend fun requestCalendarPermissions(): Boolean = withContext(Dispatchers.Main.immediate) {
        if (hasCalendarPermissions()) return@withContext true
        awaitApprovalWindowFocus()
        check(calendarPermissionReply == null) { "已有日历权限请求正在处理" }
        val reply = CompletableDeferred<Boolean>()
        calendarPermissionReply = reply
        try {
            calendarPermissionLauncher.launch(calendarPermissions)
            withTimeoutOrNull(90_000) { reply.await() } ?: false
        } finally {
            calendarPermissionReply = null
        }
    }

    private fun approvalActivityResumed() = !isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    internal suspend fun requestApproval(prompt: StudioApprovalPrompt): String? = withContext(Dispatchers.Main.immediate) {
        check(interactions.pending.value == null) { "请先完成当前会话的提问或计划审阅" }
        if (!approvalActivityResumed()) throw TaskHold(RunPhase.WAITING, "请返回 AAH 前台批准操作")
        check(pendingApproval == null) { "已有操作正在等待审批" }
        val request = PendingApproval(prompt, CompletableDeferred())
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                request.answer.completeExceptionally(TaskHold(RunPhase.WAITING, "已离开 AAH，请重新确认"))
            }
        }
        lifecycle.addObserver(observer)
        pendingApproval = request
        try {
            val answer = withTimeoutOrNull(90_000L) { request.answer.await() }
                ?: throw TaskHold(RunPhase.WAITING, "确认已过期，请重新确认")
            answer.takeIf { it.isNotBlank() }
        } finally {
            lifecycle.removeObserver(observer)
            pendingApproval = null
        }
    }

    internal suspend fun awaitApprovalWindowFocus() = withContext(Dispatchers.Main.immediate) {
        val focused = withTimeoutOrNull(1_500L) {
            while (approvalActivityResumed() && !hasWindowFocus()) delay(16L)
            approvalActivityResumed() && hasWindowFocus()
        } == true
        if (!focused) throw TaskHold(RunPhase.WAITING, "请返回 AAH 前台继续操作")
    }

    private fun displayText(text: String) = redactTaskText(text).take(12_000)

    private fun line(text: String) {
        val safe = displayText(text)
        // Only stage names go to logcat. User instructions and model text stay in the app.
        if (safe.startsWith("Codex ") || safe.startsWith("任务完成 ·") || safe.startsWith("已执行 "))
            Log.i("AAH-Codex", safe.take(150))
        synchronized(monitor) { if (logFile.length() < 64_000) logFile.appendText(safe + "\n") }
        runOnUiThread {
            lastTrace = (lastTrace + safe + "\n").takeLast(32_000)
            output = lastTrace
        }
    }
}
