package dev.aah.lab

import android.Manifest
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.util.Log
import android.view.WindowManager
import android.content.ActivityNotFoundException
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
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import java.io.File
import kotlinx.coroutines.*

open class CodingActivity : ComponentActivity() {
    private companion object {
        const val TASK_DESTINATION = "task-destination"
        const val PENDING_GRADLE_BUILD = "pending-gradle-build"
    }
    private val saf by viewModels<StudioSafModel>()
    // Window callbacks may arrive before onCreate has initialized our controller.
    private var wallpaperController: StudioWallpaperWindow? = null
    private var wallpaperFileRequests by mutableStateOf(emptySet<Int>())
    private var wallpaperPermissionPrompt by mutableStateOf(false)
    private val queue by lazy { StudioQueue.get(this) }
    private var center by mutableStateOf<String?>(null)
    private val notifyPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        wallpaperPermissionPrompt = false
    }
    private var recoveringGradleResult by mutableStateOf(false)
    private var output by mutableStateOf("")
    private var lastTrace = ""
    private var latestTitle by mutableStateOf("")
    private var latestReply by mutableStateOf("")
    private var latestMode by mutableStateOf<TaskMode?>(null)
    private var latestProjectUri by mutableStateOf<String?>(null)
    private val sessionSummary by lazy { getSharedPreferences("studio-last-task", MODE_PRIVATE) }
    private val taskStore get() = queue.store
    private val drafts by lazy { StudioDrafts(getSharedPreferences("studio-drafts", MODE_PRIVATE)) }
    private var savedTask by mutableStateOf<StudioTaskRecord?>(null)
    private val vault by lazy { ModelVault(this) }
    private val directory by lazy { File(filesDir, "workspace") }
    private val logFile by lazy { File(filesDir, "last-task.txt") }
    private var settings by mutableStateOf<ProviderSettings?>(null)
    private val enginePreferences by lazy { getSharedPreferences("studio-engine", MODE_PRIVATE) }
    private var defaultEngine by mutableStateOf(AgentEngineKind.CODEX)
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
        center = if (savedInstanceState != null) savedInstanceState.getString(TASK_DESTINATION)
            else intent.getStringExtra(OPEN_STUDIO_TASK)
        queue.attach(this)
        val wallpaperWindow = StudioWallpaperWindow(this)
        wallpaperWindow.prepareMainSurface()
        wallpaperController = wallpaperWindow
        enableEdgeToEdge()
        lifecycleScope.launch(Dispatchers.IO) {
            try { cleanInterruptedSqliteImports(applicationContext) }
            catch (failure: SqliteReadException) { Log.w("AAH", failure.message.orEmpty()) }
        }
        val storedApproval = approvalPreferences.getString("mode", null)
        approvalMode = ApprovalMode.entries.firstOrNull { it.name == storedApproval } ?: ApprovalMode.REQUEST
        defaultEngine = AgentEngineKind.fromPreference(enginePreferences.getString("kind", null))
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
            StudioTheme(wallpaperShowing = wallpaperWindow.showing) {
                StudioSystemBars(window)
                val wide = LocalConfiguration.current.screenWidthDp >= 600
                val deskPlacement = rememberSaveable(saver = StudioDeskPlacement.Saver) { StudioDeskPlacement() }
                var deskTab by rememberSaveable { mutableStateOf(DeskTab.SESSION) }
                val page = if (deskTab == DeskTab.SESSION) StudioPage.SESSION else StudioPage.PROJECTS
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
                var removal by remember { mutableStateOf<ProjectGrantRemoval?>(null) }
                var submitAfterSettings by rememberSaveable { mutableStateOf(false) }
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
                fun attachmentTarget() = project.uri?.takeIf { mode == TaskMode.PROJECT }
                val draftFile = saf.draft
                val chooseSaf = rememberStudioSafPicker(saf, ::attachmentTarget, project.name, onAccepted = {
                    document = null
                    shizukuDocument = null
                    notice = ""
                }, report = { notice = it })
                val pickDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri?.scheme == "content") {
                        draftFile.clear()
                        document = uri
                        shizukuDocument = null
                        notice = ""
                    }
                }
                val selectedFileName = selectedName(document, "所选文件")
                val selectedDatabaseName = selectedName(database, "所选数据库")
                val documentName = shizukuDocument?.path?.substringAfterLast('/') ?: selectedFileName.stable
                val unnamed = stringResource(R.string.studio_home_attachment_unnamed)
                val documentLabel = shizukuDocument?.path?.substringAfterLast('/') ?: selectedFileName.label(
                    unnamed, stringResource(R.string.studio_home_attachment_file))
                val databaseLabel = selectedDatabaseName.label(
                    unnamed, stringResource(R.string.studio_home_attachment_database))
                val attachments = StudioTurnAttachments(document, documentName, shizukuDocument,
                    database, selectedDatabaseName.stable, projectAttachment = draftFile.selected)
                val hasAttachments = !attachments.isEmpty || draftFile.missing
                fun clearDocuments() {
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
                fun confirmForget(workspace: Boolean) {
                    wallpaperWindow.offer(null)
                    try { removal = project.previewRemoval(workspace) }
                    catch (failure: Exception) { notice = failure.message ?: "无法核对目录授权，请重试" }
                }
                fun openChanges(change: String?) {
                    wallpaperWindow.offer(null)
                    reviewId = change
                    reviewingChanges = true
                }
                var showGradleJobs by rememberSaveable { mutableStateOf(false) }
                var showDelivery by rememberSaveable { mutableStateOf(false) }
                var showExtensionSettings by rememberSaveable { mutableStateOf(false) }
                val agentPrompt by interactions.pending.collectAsState()
                val activeTask by queue.active.collectAsState()
                val records by queue.records.collectAsState()
                val activeRecord = activeTask?.record
                val activeTestsOnlyTarget = activeRecord?.takeIf { it.canRequestTestsOnly && it.run?.testsOnly != true }
                    ?.let { record -> record.run?.let { StudioTestScopeApprovalTarget(record.changeId, it.attempt) } }
                val liveRecord = records.firstOrNull { it.changeId == savedTask?.changeId }
                val modeScope = settings?.let { projectTaskScope(mode, it) }
                val currentRecord = liveRecord ?: savedTask
                val visibleRecord = currentRecord?.takeIf {
                    !drafting && when (it.run?.kind) {
                        RunKind.BUILD -> mode == TaskMode.PROJECT && it.scope.target == project.uri?.toString()
                        RunKind.TEST -> mode == TaskMode.CODE
                        else -> it.scope == modeScope
                    }
                }
                val currentProject = project.uri?.toString()
                val projectMode = mode == TaskMode.PROJECT
                var primaryOnlyFor by rememberSaveable(currentProject) { mutableStateOf<String?>(null) }
                var primaryOnlyReason by remember(currentProject) { mutableStateOf<StudioPrimaryOnlyReason?>(null) }
                val primaryOnlyDraft = projectMode && currentProject != null && currentProject == primaryOnlyFor
                val projectBusy = studioProjectReserved(currentProject, activeRecord, records)
                val reserved = if (mode == TaskMode.CODE) {
                    activeRecord?.scope?.mode == TaskMode.CODE ||
                        records.any { it.scope.mode == TaskMode.CODE && it.phase == RunPhase.QUEUED }
                } else projectBusy
                val sameScope = when {
                    currentRecord?.run?.kind == RunKind.MODEL && modeScope != currentRecord.scope -> false
                    latestMode == null -> projectMode && currentProject != null && latestTitle == "本机构建 APK · " + project.name
                    latestMode == TaskMode.NEW_PROJECT -> mode == TaskMode.NEW_PROJECT && latestProjectUri == project.workspaceUri?.toString()
                    latestProjectUri != null -> projectMode && latestProjectUri == currentProject
                    else -> latestMode == mode
                }
                val title = if (sameScope) latestTitle else ""
                val showRecord = sameScope && !drafting
                val displayedRecord = visibleRecord?.takeIf { showRecord && title == displayText(it.task) }
                val draftTarget = when (mode) {
                    TaskMode.PROJECT -> currentProject
                    TaskMode.NEW_PROJECT -> project.workspaceUri?.toString()
                    else -> null
                }
                val namespace = remember(modeScope, mode, draftTarget) {
                    (modeScope ?: StudioTaskScope(mode, draftTarget, "", "")).draftNamespace()
                }
                val inputKey = draftKey(namespace, displayedRecord?.sessionId)
                val draft by remember(inputKey) { derivedStateOf { drafts[inputKey] } }
                var composerExpanded by key(inputKey) { rememberSaveable { mutableStateOf(false) } }
                val task = draft.text
                val quote = draft.quote
                fun changeTask(text: String) { drafts[inputKey] = drafts[inputKey].copy(text = text) }
                fun hasDraft(id: String?) = drafts.has(draftKey(namespace, id))
                LaunchedEffect(inputKey, draft) {
                    delay(350)
                    drafts.flush()
                }
                DisposableEffect(inputKey) { onDispose { drafts.flush() } }
                val displayedExecution = activeTask?.takeIf { it.record.changeId == displayedRecord?.changeId }
                val running = displayedRecord != null && liveRecord?.phase?.let { it.busy || it == RunPhase.QUEUED ||
                    it == RunPhase.WAITING && displayedExecution != null } == true
                fun requestTestsOnly(target: StudioTestScopeApprovalTarget) {
                    if (!approvalActivityResumed()) {
                        notice = "未更改任务要求。请返回 AAH 前台重试。"
                        return
                    }
                    notice = try {
                        when (queue.requestTestsOnly(target.changeId, target.attempt)) {
                            StudioTestScopeResult.APPLIED -> "已更改 · $STUDIO_TESTS_ONLY"
                            StudioTestScopeResult.ALREADY_APPLIED -> "当前任务已是「$STUDIO_TESTS_ONLY」"
                            StudioTestScopeResult.NOT_RUNNING -> "未更改要求：原任务当前不可更改"
                        }
                    } catch (_: Exception) {
                        "无法更改任务要求，请查看当前任务状态"
                    }
                }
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
                val panel = center?.let { StudioPage.TASKS to it } ?: libraryPage?.let { StudioPage.LIBRARY to it }
                val focus = LocalFocusManager.current
                val keyboard = LocalSoftwareKeyboardController.current
                fun hideKeyboard() {
                    focus.clearFocus()
                    keyboard?.hide()
                }
                fun closePanel() { center = null; libraryPage = null }
                fun navigate(next: StudioPage) {
                    if (next == (panel?.first ?: page)) return
                    hideKeyboard()
                    closePanel()
                    when (next) {
                        StudioPage.TASKS -> center = ""
                        StudioPage.LIBRARY -> libraryPage = ""
                        StudioPage.SESSION -> deskTab = DeskTab.SESSION
                        StudioPage.PROJECTS -> deskTab = DeskTab.FILES
                    }
                }
                LaunchedEffect(center) {
                    if (center != null) {
                        libraryPage = null
                        hideKeyboard()
                    }
                }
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
                                closePanel()
                                mode = if (create) TaskMode.NEW_PROJECT else TaskMode.PROJECT
                                drafting = false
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
                var showProjectRoster by rememberSaveable(currentProject) { mutableStateOf(false) }
                var rosterFeedback by remember(currentProject) { mutableStateOf("") }
                var rosterError by remember(currentProject) { mutableStateOf(false) }
                var secondaryPickerOwner by rememberSaveable { mutableStateOf<String?>(null) }
                val rosterHasUnfinishedTask = currentProject != null && records.any {
                    it.scope.mode == TaskMode.PROJECT && it.scope.target == currentProject &&
                        it.run?.kind == RunKind.MODEL && it.status == StudioTaskStatus.RUNNING
                }
                val canEditProjectRoster = controlsEnabled && currentProject != null && pendingApproval == null &&
                    !rosterHasUnfinishedTask
                val chooseSecondary = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                    val owner = secondaryPickerOwner
                    secondaryPickerOwner = null
                    if (uri != null && owner != null) {
                        if (project.uri?.toString() != owner || !canEditProjectRoster) {
                            notice = "主工程或任务状态已变更，请重新打开任务工程后选择"
                        } else {
                            selectingDirectory = true
                            rosterFeedback = ""
                            scope.launch {
                                try {
                                    val added = project.addSecondary(uri, expectedPrimary = Uri.parse(owner))
                                    rosterError = false
                                    rosterFeedback = "已添加次工程 · ${added.studioTaskLabel()}"
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    rosterError = true
                                    rosterFeedback = failure.message ?: "无法添加可写次工程，请检查目录授权"
                                } finally {
                                    selectingDirectory = false
                                }
                            }
                        }
                    }
                }
                fun openProjectRoster() {
                    if (controlsEnabled && currentProject != null) {
                        hideKeyboard()
                        showProjectRoster = true
                    }
                }
                fun installArtifact() {
                    val artifact = project.apk ?: return
                    scope.launch {
                        try {
                            installation.install(project, artifact)
                            notice = "已安装并核验 · ${artifact.applicationId}"
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { notice = e.message ?: "安装失败" }
                    }
                }
                var exportingApk by remember { mutableStateOf<ProjectApk?>(null) }
                val saveApk = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")) { target ->
                    val built = exportingApk
                    exportingApk = null
                    if (target != null && (built == null || built != project.apk)) {
                        notice = "构建产物已更改，请重新选择导出"
                    } else if (target != null && built != null) scope.launch {
                        try { withContext(Dispatchers.IO) { project.export(target, built) }; notice = "已导出 · ${built.displayName}" }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (failure: Exception) { notice = "导出失败 · ${failure.message}" }
                    }
                }
                fun showMode(next: TaskMode) {
                    if (!controlsEnabled) return
                    closePanel()
                    mode = next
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

                fun submit(): Boolean {
                    val current = drafts[inputKey]
                    val instruction = studioInstruction(current.text, current.quote)
                    if (!controlsEnabled || running || instruction.isEmpty()) return false
                    if (current.quote != null && instruction.length > EngineSession.MAX_TASK_TEXT) {
                        notice = "加上引用后超过 ${EngineSession.MAX_TASK_TEXT} 字，请缩短问题或移除引用"
                        return false
                    }
                    deskTab = DeskTab.SESSION
                    val target = attachmentTarget()?.toString()
                    val issue = draftFile.submissionIssue(target, attachments.projectAttachment)
                    val projects = studioTurnProjects(target, primaryOnlyFor, project.secondaryProjects.isNotEmpty(), !attachments.isEmpty)
                    when {
                        issue != null -> notice = issue
                        mode == TaskMode.PROJECT && project.uri == null -> chooseTree.launch(null)
                        mode == TaskMode.PROJECT && currentProject != target -> notice = "工程已切换，请核对后再发送"
                        mode == TaskMode.NEW_PROJECT && project.workspaceUri == null -> chooseWorkspace.launch(null)
                        projects == StudioTurnProjects.ASK_PRIMARY -> primaryOnlyReason = StudioPrimaryOnlyReason.ATTACHMENTS
                        settings == null -> {
                            submitAfterSettings = true
                            wallpaperWindow.offer(null)
                            editSettings = true
                        }
                        else -> if (enqueue(instruction, mode, RunKind.MODEL, attachments, displayedRecord,
                            primaryOnly = projects == StudioTurnProjects.PRIMARY_ONLY)) {
                            drafting = false
                            primaryOnlyFor = null
                            // Confirmation and provider setup can resume submission outside the composer.
                            composerExpanded = false
                            drafts[inputKey] = StudioDraft()
                            clearDocuments()
                            return true
                        }
                    }
                    return false
                }

                val snackbar = remember { SnackbarHostState() }
                val clearedDraftLabel = stringResource(R.string.studio_home_draft_cleared)
                val undoDraftLabel = stringResource(R.string.studio_home_draft_undo)
                fun clearDraft() {
                    val previous = drafts[inputKey]
                    if (previous.empty) return
                    drafts[inputKey] = StudioDraft()
                    scope.launch {
                        snackbar.currentSnackbarData?.dismiss()
                        val result = snackbar.showSnackbar(clearedDraftLabel, actionLabel = undoDraftLabel,
                            duration = SnackbarDuration.Long)
                        if (result == SnackbarResult.ActionPerformed) drafts.restoreIfEmpty(inputKey, previous)
                    }
                }
                val removedAttachmentsLabel = stringResource(R.string.studio_home_attachments_removed)
                val restoreAttachmentsLabel = stringResource(R.string.studio_home_attachments_restore)
                val changedAttachmentsLabel = stringResource(R.string.studio_home_attachments_changed)
                fun leaveDraft() {
                    val previousPrimary = primaryOnlyFor
                    primaryOnlyFor = null
                    if (!hasAttachments) return
                    val other = attachments.copy(projectAttachment = null)
                    val undo = draftFile.holdForUndo()
                    clearDocuments()
                    scope.launch {
                        try {
                            snackbar.currentSnackbarData?.dismiss()
                            val result = snackbar.showSnackbar(removedAttachmentsLabel, actionLabel = restoreAttachmentsLabel,
                                duration = SnackbarDuration.Long)
                            if (result == SnackbarResult.ActionPerformed && document == null &&
                                database == null && shizukuDocument == null && !draftFile.visible && draftFile.pending == null) {
                                if (undo != null && !draftFile.restore(undo, attachmentTarget()?.toString())) {
                                    notice = changedAttachmentsLabel
                                    return@launch
                                }
                                primaryOnlyFor = previousPrimary?.takeIf { it == attachmentTarget()?.toString() }
                                document = other.document
                                shizukuDocument = other.shizukuDocument
                                database = other.database
                            }
                        } finally {
                            draftFile.forget(undo)
                        }
                    }
                }
                fun newConversation(scope: TaskMode = mode) {
                    if (!controlsEnabled) return
                    showMode(scope)
                    leaveDraft()
                    drafting = true
                }

                fun restoreSession(record: StudioTaskRecord) {
                    if (savedTask?.sessionId != record.sessionId || drafting) leaveDraft()
                    closePanel()
                    showSavedProjectSession(record)
                    drafting = false
                    showConversationHistory = false
                    mode = record.scope.mode
                    deskTab = DeskTab.SESSION
                }

                fun selectSession(id: String) {
                    val target = modeScope ?: return
                    if (!controlsEnabled) return
                    openingSession = true
                    scope.launch {
                        try {
                            val record = withContext(Dispatchers.IO) { taskStore.select(target, id) }
                            if (record != null) restoreSession(record) else notice = "该对话已不可用"
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            notice = error.message ?: "无法打开对话"
                        } finally {
                            openingSession = false
                        }
                    }
                }

                fun prepareAcceptanceDraft() {
                    showMode(TaskMode.PROJECT)
                    if (task.isBlank()) changeTask("验收本工程已安装的应用，读取并概括可见控件。")
                }

                fun prepareUiCheck() {
                    showArtifactActions = false
                    if (!controlsEnabled || currentProject == null || currentProject != project.uri?.toString()) return
                    if (studioTurnProjects(currentProject, primaryOnlyFor, project.secondaryProjects.isNotEmpty(),
                            needsSingleProject = true) == StudioTurnProjects.ASK_PRIMARY) {
                        primaryOnlyReason = StudioPrimaryOnlyReason.ACCEPTANCE
                    } else prepareAcceptanceDraft()
                }

                val homeResources = LocalResources.current
                val resourceActions = buildList {
                    if (attachmentTarget() != null) add(StudioProjectAction(StudioSymbol.Files,
                        if (draftFile.visible) homeResources.getString(R.string.studio_home_replace_text_zip) else homeResources.getString(R.string.studio_home_add_text_zip), run = chooseSaf))
                    add(StudioProjectAction(StudioSymbol.File,
                        if (attachments.hasDocument || draftFile.visible) homeResources.getString(R.string.studio_home_replace_file) else homeResources.getString(R.string.studio_home_add_file), run = ::chooseDocument))
                    add(StudioProjectAction(StudioSymbol.Database,
                        if (database == null) homeResources.getString(R.string.studio_home_add_database) else homeResources.getString(R.string.studio_home_replace_database), run = ::chooseDatabase))
                    add(StudioProjectAction(StudioSymbol.FolderOpen, homeResources.getString(R.string.studio_home_shizuku_files)) { showShizukuFiles = true })
                    if (!draft.empty) add(StudioProjectAction(StudioSymbol.Close, homeResources.getString(R.string.studio_home_clear_draft),
                        startsGroup = true, run = ::clearDraft))
                }
                val target = when (mode) {
                    TaskMode.NEW_PROJECT -> homeResources.getString(R.string.studio_home_new_project)
                    TaskMode.PROJECT -> project.name.ifBlank { homeResources.getString(R.string.studio_home_current_project) }
                    else -> homeResources.getString(R.string.studio_home_private_workspace)
                }
                val targets = buildList {
                    if (project.uri != null) {
                        add(StudioProjectAction(StudioSymbol.Folder, project.name.ifBlank { homeResources.getString(R.string.studio_home_current_project) },
                            selected = mode == TaskMode.PROJECT) { showMode(TaskMode.PROJECT) })
                    }
                    add(StudioProjectAction(StudioSymbol.Brackets, homeResources.getString(R.string.studio_home_private_workspace), selected = mode == TaskMode.CODE) {
                        showMode(TaskMode.CODE)
                    })
                    add(StudioProjectAction(StudioSymbol.Plus, homeResources.getString(R.string.studio_home_new_project), startsGroup = true,
                        selected = mode == TaskMode.NEW_PROJECT, run = ::beginProject))
                    add(StudioProjectAction(StudioSymbol.FolderOpen, homeResources.getString(R.string.studio_home_open_project)) { chooseTree.launch(project.uri) })
                    if (mode == TaskMode.NEW_PROJECT || wide) {
                        add(StudioProjectAction(StudioSymbol.Workspace,
                            if (project.workspaceUri == null) homeResources.getString(R.string.studio_home_choose_workspace) else homeResources.getString(R.string.studio_home_replace_workspace), startsGroup = true) {
                            chooseWorkspace.launch(project.workspaceUri)
                        })
                        if (project.workspaceUri != null) add(StudioProjectAction(StudioSymbol.Unlink,
                            homeResources.getString(R.string.studio_home_remove_workspace)) { confirmForget(true) })
                    }
                }
                val attachmentChips: @Composable () -> Unit = {
                    if (hasAttachments || primaryOnlyDraft) StudioToolRow {
                        if (primaryOnlyDraft) StudioAttachmentChip(homeResources.getString(R.string.studio_home_primary_only), StudioSymbol.Folder, controlsEnabled,
                            remove = { primaryOnlyFor = null })
                        if (draftFile.visible) StudioSafChip(draftFile.selected, project.name, controlsEnabled,
                            choose = chooseSaf, remove = draftFile::clear)
                        if (attachments.hasDocument) StudioAttachmentChip(documentLabel, StudioSymbol.File, controlsEnabled, remove = {
                            document = null
                            shizukuDocument = null
                        })
                        if (database != null) StudioAttachmentChip(databaseLabel, StudioSymbol.Database, controlsEnabled,
                            open = { previewDatabase = true }, remove = { database = null })
                    }
                }

                fun localBuild() {
                    if (!controlsEnabled || project.uri == null) return
                    showMode(TaskMode.PROJECT)
                    drafting = false
                    enqueue("本机构建 APK · " + project.name, TaskMode.PROJECT, RunKind.BUILD)
                }

                fun buildManuallySigned() {
                    if (!controlsEnabled || project.uri == null) return
                    showMode(TaskMode.PROJECT)
                    drafting = false
                    enqueue("本机自有签名构建 · " + project.name, TaskMode.PROJECT, RunKind.BUILD, releaseBuild = true)
                }

                fun install() = installArtifact()
                fun export() {
                    if (exportingApk != null) return
                    val artifact = project.apk ?: return
                    exportingApk = artifact
                    try { saveApk.launch(artifact.displayName) }
                    catch (_: ActivityNotFoundException) {
                        exportingApk = null
                        notice = "未找到系统保存位置"
                    }
                }
                fun openSettings() {
                    wallpaperWindow.offer(null)
                    submitAfterSettings = false
                    editSettings = true
                }
                fun closeSettings() {
                    showExtensionSettings = false
                    editSettings = false
                    submitAfterSettings = false
                }
                fun openProjectFile(path: String?) {
                    wallpaperWindow.offer(null)
                    mode = TaskMode.PROJECT
                    editorPath = path
                    editFiles = true
                }
                BackHandler(enabled = panel == null && deskTab != DeskTab.SESSION) {
                    deskTab = DeskTab.SESSION
                }
                LaunchedEffect(notice) {
                    if (notice.isNotBlank()) {
                        snackbar.showSnackbar(notice, withDismissAction = true)
                        notice = ""
                    }
                }
                val deliveryTitle = if (visibleRecord != null && visibleRecord.deliveryChangeId == visibleRecord.changeId &&
                    latestTitle == displayText(visibleRecord.task)) homeResources.getString(R.string.studio_home_delivery) else homeResources.getString(R.string.studio_home_last_delivery)
                val projectScope = settings?.let { projectTaskScope(TaskMode.PROJECT, it) }
                val gradleJobs: (() -> Unit)? = if (projectScope != null && gradleWorker.supportsJobs()) {
                    { showGradleJobs = true }
                } else null
                val review: () -> Unit = { openChanges(null) }
                val preflight = rememberBuildPreflightAction(project, gradleWorker) { notice = it }
                val importSkill = rememberStudioSkillPicker(queue, changeJournal,
                    writable = controlsEnabled && currentProject != null && !projectBusy,
                    onChanged = { fileRevision++ },
                    onReview = ::openChanges,
                    report = { notice = it })
                val openLocalZip = rememberStudioLocalArchivePicker(report = { notice = it })
                val openLocalMedia = rememberStudioLocalMediaPicker(report = { notice = it })
                val tools = buildList {
                    add(StudioProjectAction(StudioSymbol.Package, homeResources.getString(R.string.studio_home_preview_zip), run = openLocalZip))
                    add(StudioProjectAction(StudioSymbol.Play, homeResources.getString(R.string.studio_home_preview_media), run = openLocalMedia))
                    if (mode == TaskMode.PROJECT && project.uri != null) {
                        add(StudioProjectAction(StudioSymbol.Layers, homeResources.getString(R.string.studio_home_task_projects), run = ::openProjectRoster))
                        if (!wide) {
                            add(StudioProjectAction(StudioSymbol.Files, homeResources.getString(R.string.studio_home_project_files)) { openProjectFile(null) })
                            add(StudioProjectAction(StudioSymbol.Build, homeResources.getString(R.string.studio_home_build_apk), run = ::localBuild))
                        }
                        add(StudioProjectAction(StudioSymbol.Key, homeResources.getString(R.string.studio_home_build_signed), run = ::buildManuallySigned))
                        add(StudioProjectAction(StudioSymbol.Check, homeResources.getString(R.string.studio_home_preflight), run = preflight))
                        add(StudioProjectAction(StudioSymbol.Git, homeResources.getString(R.string.studio_home_changes), run = review))
                        add(StudioProjectAction(StudioSymbol.Download, homeResources.getString(R.string.studio_home_import_skill), !projectBusy, run = importSkill))
                        if (visibleRecord?.delivery != null) {
                            add(StudioProjectAction(StudioSymbol.Package, deliveryTitle) { showDelivery = true })
                        }
                        if (gradleJobs != null) add(StudioProjectAction(StudioSymbol.Build, homeResources.getString(R.string.studio_home_gradle_jobs), run = gradleJobs))
                    }
                    if (mode == TaskMode.CODE) {
                        add(StudioProjectAction(StudioSymbol.Files, homeResources.getString(R.string.studio_home_workspace_files)) { editFiles = true })
                        add(StudioProjectAction(StudioSymbol.Play, homeResources.getString(R.string.studio_home_compile_test)) {
                            drafting = false
                            enqueue("本机编译测试", TaskMode.CODE, RunKind.TEST)
                        })
                    }
                    if (approvalMode == ApprovalMode.FULL && (mode == TaskMode.CODE ||
                        (mode == TaskMode.PROJECT && project.uri != null))) {
                        add(StudioProjectAction(StudioSymbol.Terminal, homeResources.getString(R.string.studio_home_run_script), !reserved) { editScript = true })
                    }
                }
                var historyRevision by remember { mutableIntStateOf(0) }
                val recent = key(modeScope) {
                    produceState(emptyList<StudioTaskSummary>(), wide, modeScope, savedTask?.changeId, running, historyRevision) {
                        if (wide && modeScope != null && !running) {
                            try {
                                value = withContext(Dispatchers.IO) { taskStore.recent(modeScope) }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (error: Exception) {
                                notice = error.message ?: "无法读取对话"
                            }
                        }
                    }.value
                }
                val history: (() -> Unit)? = if (modeScope != null && mode != TaskMode.NEW_PROJECT) {
                    {
                        wallpaperWindow.offer(null)
                        hideKeyboard()
                        showConversationHistory = true
                    }
                } else null
                var findRequest by remember(modeScope) { mutableStateOf<StudioFindRequest?>(null) }
                fun findIn(record: StudioTaskRecord, query: String) {
                    hideKeyboard()
                    val liveText = if (record.status == StudioTaskStatus.RUNNING) queue.liveProgress.value?.takeIf {
                        it.changeId == record.changeId && it.attempt == record.run?.attempt
                    }?.snapshot?.text.orEmpty() else null
                    findRequest = StudioFindRequest(record.sessionId, query, record.changeId, record.task, liveText)
                }
                val find: (() -> Unit)? = displayedRecord?.takeIf {
                    it.scope == modeScope && (it.run == null || it.run.kind == RunKind.MODEL)
                }?.let { record -> { findIn(record, "") } }
                val inputFocus = remember { FocusRequester() }
                var focusComposer by remember { mutableStateOf(false) }
                val displayedAttempt = displayedRecord?.run?.attempt
                var showTestsOnly by rememberSaveable(displayedRecord?.changeId, displayedAttempt) { mutableStateOf(false) }
                LaunchedEffect(pendingApproval, agentPrompt) {
                    if (pendingApproval != null || agentPrompt != null) showTestsOnly = false
                }
                val testsOnlyTarget = activeTestsOnlyTarget?.takeIf {
                    running && controlsEnabled && displayedRecord?.changeId == it.changeId && displayedAttempt == it.attempt
                }
                val session: @Composable () -> Unit = {
                    if (focusComposer && LocalStudioActive.current) LaunchedEffect(Unit) {
                        inputFocus.requestFocus()
                        keyboard?.show()
                        focusComposer = false
                    }
                    val progress by queue.liveProgress.collectAsState()
                    val live = progress?.takeIf {
                        displayedRecord?.changeId == it.changeId && displayedAttempt == it.attempt
                    }?.snapshot
                    // The persisted reply is already present in the terminal record, before
                    // the saved-session refresh effect. Replace the draft on that same frame.
                    val reply = if (displayedRecord?.run?.kind == RunKind.MODEL &&
                        displayedRecord.status == StudioTaskStatus.COMPLETED
                    ) displayText(displayedRecord.reply().orEmpty()) else latestReply
                    StudioSession(
                        mode, project, if (showRecord) title else "",
                        if (showRecord) output else "", if (showRecord) reply else "",
                        running, task, ::changeTask, controlsEnabled,
                        settings?.let { if (it.chatGpt == null) it.model else "${stringResource(R.string.studio_settings_plan)} · ${it.model}" },
                        displayedRecord?.run?.takeIf { running && it.kind == RunKind.MODEL }?.engine ?: defaultEngine,
                        resources = resourceActions, tools = tools, attachments = attachmentChips,
                        quote = quote, changeQuote = { drafts[inputKey] = drafts[inputKey].copy(quote = it) },
                        draftKey = inputKey, focusDraft = { focusComposer = true },
                        composerExpanded = composerExpanded, toggleComposer = { composerExpanded = !composerExpanded },
                        onSettings = ::openSettings, onCreate = ::beginProject,
                        onOpen = { chooseTree.launch(project.uri) }, onBuild = ::localBuild,
                        onWorkspace = { chooseWorkspace.launch(project.workspaceUri) },
                        onRun = ::submit, onCancel = ::cancelTask,
                        conversationStore = taskStore,
                        onChangeRequirements = if (testsOnlyTarget != null) {
                            { hideKeyboard(); showTestsOnly = true }
                        } else null,
                        onArtifact = { if (wide) deskTab = DeskTab.BUILD else openArtifactActions() },
                        onSource = ::openProjectFile, record = displayedRecord, journal = changeJournal,
                        revision = fileRevision, wide = wide, inputFocus = inputFocus, live = live, onReview = {
                            openChanges(displayedRecord?.changeId)
                        },
                    ) {
                        val publishedSummary by StudioProviderSummaryPresentation.current.collectAsState()
                        if (showRecord) publishedSummary?.forConversation(displayedRecord, settings)?.let {
                            StudioProviderSummaryCard(it)
                        }
                        if (displayedRecord != null) {
                            StudioAgentProgress(displayedExecution, displayedRecord)
                        }
                    }
                }
                fun openTaskConversation(record: StudioTaskRecord) {
                    if (!controlsEnabled) return
                    openingSession = true
                    scope.launch {
                        try {
                            // The task inspector shows an archived turn. The conversation opens at its latest turn.
                            val latest = withContext(Dispatchers.IO) {
                                taskStore.conversationFromTask(record.scope, record.sessionId)
                                    ?: error("无法确定该对话的最新一轮，请在任务详情中查看所选记录")
                            }
                            latest.checkConversationProvider(settings)
                            if (latest.scope.mode == TaskMode.PROJECT && project.uri?.toString() != latest.target) {
                                project.reopen(Uri.parse(requireNotNull(latest.target)), latest.run?.project ?: "Android 工程")
                            }
                            if (latest.run?.kind == RunKind.MODEL &&
                                settings?.let { projectTaskScope(latest.scope.mode, it) } != latest.scope) {
                                error("请先恢复原工程与模型配置")
                            }
                            restoreSession(latest)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            notice = error.message ?: "无法打开对话"
                        } finally {
                            openingSession = false
                        }
                    }
                }
                val overlays: @Composable (Pair<StudioPage, String>) -> Unit = { displayed ->
                    if (displayed.first == StudioPage.TASKS) {
                        TaskCenter(queue, records, displayed.second, select = { center = it }, close = { center = null },
                            version = { libraryPage = it; center = null },
                            notifications = { launchWallpaperPermission { notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS) } },
                            open = ::openTaskConversation, composeTask = {
                                closePanel()
                                deskTab = DeskTab.SESSION
                                focusComposer = true
                            })
                    } else {
                        StudioLibraryPage(queue, displayed.second, close = { libraryPage = null },
                            selectVersion = { if (libraryPage == displayed.second) libraryPage = it },
                            startWorkEnabled = controlsEnabled,
                            startWork = {
                                if (controlsEnabled) {
                                    if (project.uri == null) beginProject()
                                    else {
                                        closePanel()
                                        deskTab = DeskTab.BUILD
                                    }
                                }
                            },
                            onTask = { libraryPage = null; center = it },
                            onProject = { original ->
                                libraryPage = null
                                val origin = original?.takeIf { record ->
                                    settings?.let { projectTaskScope(TaskMode.PROJECT, it) } == record.scope
                                }
                                if (origin != null) openTaskConversation(origin)
                                else newConversation(TaskMode.PROJECT)
                            })
                    }
                }
                val photo = rememberStudioPhotoWallpaper()
                val privateSurface = editSettings || showExtensionSettings || pendingApproval != null || agentPrompt != null ||
                    selectingDirectory || wallpaperFileRequests.isNotEmpty() || wallpaperPermissionPrompt ||
                    exportingApk != null || editFiles || editScript || previewDatabase || reviewingChanges ||
                    removal != null || primaryOnlyReason != null || showConversationHistory || showProjectRoster || secondaryPickerOwner != null ||
                    showTestsOnly || showArtifactActions || showShizukuFiles || showGradleJobs || showDelivery || findRequest != null
                val visual = LocalStudioVisuals.current
                val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
                val systemWallpaper = LocalStudioSystemWallpaper.current
                val workspacePhoto = photo.frame(landscape).takeIf {
                    !systemWallpaper.selected(Build.VERSION.SDK_INT) &&
                        studioPhotoVisible(wide, deskTab, panel != null, privateSurface, visual.highContrast)
                }
                val wallpaperTint = studioWallpaperTint(
                    Build.VERSION.SDK_INT, visual.mode, visual.highContrast, privateSurface,
                    systemWallpaper, LocalStudioMistAppearance.current,
                )
                SideEffect { wallpaperWindow.offer(wallpaperTint) }
                StudioDestinations(
                    panel?.first ?: page, showNavigation = !wide, onPage = ::navigate,
                    useWallpaper = wallpaperTint != null && wallpaperWindow.showing, photo = workspacePhoto,
                    showLandscape = photo.image == null && !systemWallpaper.selected(Build.VERSION.SDK_INT),
                ) {
                    if (wide) {
                        StudioDeskFrame(
                            placement = deskPlacement,
                            allowFold = !privateSurface,
                            projectName = project.name.takeIf { project.uri != null }, taskTitle = title,
                            target = target, targets = targets, panel = panel, overlays = overlays,
                            onHistory = history, onFind = find, onReturn = ::closePanel, sessions = recent,
                            hasDraft = ::hasDraft,
                            selectedId = displayedRecord?.sessionId ?: savedTask?.takeIf {
                                drafting && it.scope == modeScope
                            }?.sessionId, onSelect = ::selectSession,
                            tab = deskTab, onTab = { deskTab = it },
                            onWorkspaceSize = { photo.measure(landscape, it) },
                            onNew = { newConversation() }, onCreate = ::beginProject,
                            onTasks = { navigate(StudioPage.TASKS) }, onLibrary = { navigate(StudioPage.LIBRARY) },
                            onOpen = { chooseTree.launch(project.uri) }, onSettings = ::openSettings,
                            canChangeProject = controlsEnabled, drafting = drafting,
                            onRestore = {
                                leaveDraft()
                                drafting = false
                                deskTab = DeskTab.SESSION
                            },
                        ) { displayedTab ->
                            when (displayedTab) {
                                DeskTab.SESSION -> session()
                                DeskTab.FILES -> DeskFiles(project, controlsEnabled, projectBusy, select = { chooseTree.launch(project.uri) },
                                    open = ::openProjectFile, forget = { confirmForget(false) },
                                    createProject = ::beginProject, onReview = review, importSkill = importSkill, refreshKey = fileRevision,
                                    onTaskProjects = ::openProjectRoster)
                                DeskTab.BUILD -> DeskBuild(project, controlsEnabled, buildScreenshot,
                                    select = { chooseTree.launch(project.uri) }, build = ::localBuild,
                                    buildSigned = ::buildManuallySigned, install = ::install, export = ::export, verify = ::prepareUiCheck,
                                    createProject = ::beginProject, onGradle = gradleJobs,
                                    builds = remember(records, currentProject) {
                                        records.filter { item ->
                                            currentProject != null && item.target == currentProject &&
                                                (item.run?.kind == RunKind.BUILD || item.run?.fact("apk") != null)
                                        }.sortedByDescending { it.updatedAtMillis }.take(3)
                                    }, onTask = { center = it })
                            }
                        }
                    } else StudioWorkspaceLayer(panel, overlays) {
                        StudioShell(page, target, targets, controlsEnabled, history,
                            onNew = if ((showRecord && title.isNotBlank()) || task.isNotBlank() || hasAttachments || quote != null) {
                                { newConversation() }
                            } else null,
                            onFind = find, onSettings = ::openSettings, onWorkspaceSize = { photo.measure(landscape, it) },
                        ) { displayedPage ->
                            if (displayedPage == StudioPage.PROJECTS) {
                                StudioProjects(project = project, enabled = controlsEnabled, reserved = projectBusy,
                                    onReview = review, importSkill = importSkill,
                                    onGradle = gradleJobs, openProject = { showMode(TaskMode.PROJECT) },
                                    createProject = ::beginProject,
                                    chooseProject = { chooseTree.launch(project.uri) },
                                    chooseWorkspace = { chooseWorkspace.launch(project.workspaceUri) },
                                    forget = ::confirmForget, editor = { openProjectFile(null) },
                                    build = ::localBuild, buildSigned = ::buildManuallySigned, onArtifact = ::openArtifactActions,
                                    privateWorkspace = { showMode(TaskMode.CODE) }, onTaskProjects = ::openProjectRoster)
                            } else session()
                        }
                    }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        val inChat = deskTab == DeskTab.SESSION
                        SnackbarHost(snackbar, Modifier.padding(bottom = if (panel == null && inChat) 112.dp else 8.dp))
                    }
                }
                if (showArtifactActions) project.apk?.let { artifact ->
                    StudioArtifactSheet(artifact, controlsEnabled, buildScreenshot, ::install, ::export,
                        verify = ::prepareUiCheck, dismiss = { showArtifactActions = false })
                }
                primaryOnlyReason?.let { reason ->
                    StudioPrimaryOnlyDialog(project.name, reason,
                        enabled = controlsEnabled && (reason != StudioPrimaryOnlyReason.ATTACHMENTS || !running),
                        onClose = { primaryOnlyReason = null }) {
                        primaryOnlyReason = null
                        if (currentProject == null || currentProject != project.uri?.toString()) {
                            notice = "工程已切换，请重新确认"
                        } else {
                            primaryOnlyFor = currentProject
                            if (reason == StudioPrimaryOnlyReason.ATTACHMENTS) submit() else prepareAcceptanceDraft()
                        }
                    }
                }
                if (modeScope != null) findRequest?.let { request ->
                    if (request.matches(displayedRecord)) {
                        StudioFindDialog(modeScope, taskStore, request) { findRequest = null }
                    } else SideEffect { findRequest = null }
                }
                if (showConversationHistory && modeScope != null) {
                    StudioProjectHistoryDialog(modeScope, taskStore, displayedRecord?.sessionId, drafts,
                        onResumeCurrent = {
                            showConversationHistory = false
                            showMode(mode)
                        },
                        onSelect = { record, term ->
                            restoreSession(record)
                            if (term.isNotEmpty()) findIn(record, term)
                        }, onNew = {
                            showConversationHistory = false
                            newConversation(mode)
                        }, onClose = { showConversationHistory = false }, onChanged = { historyRevision++ })
                }
                if (showGradleJobs && projectScope != null) {
                    val refs = displayedRecord?.takeIf { it.scope == projectScope }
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
                            openChanges(visibleRecord.deliveryChangeId)
                        },
                        openJobs = { showDelivery = false; showGradleJobs = true }, onClose = { showDelivery = false })
                }
                if (showShizukuFiles) ShizukuFilesDialog(lifecycle, onUseDocument = { snapshot ->
                    showShizukuFiles = false
                    document = null
                    draftFile.clear()
                    shizukuDocument = snapshot
                }) { showShizukuFiles = false }
                if (previewDatabase) database?.let { DatabasePreview(it) { previewDatabase = false } }
                if (reviewingChanges) project.uri?.let { uri ->
                    ProjectChangesDialog(remember(uri) { AndroidProjectTree(applicationContext, uri) },
                        changeJournal, queue, initialId = reviewId, writable = !projectBusy,
                        onChanged = { if (project.uri == uri) project.rememberApk(null); fileRevision++ },
                        onClose = { reviewingChanges = false; reviewId = null })
                }
                if (editScript && !reserved && approvalMode == ApprovalMode.FULL) {
                    ProjectScriptDialog(run = { script, path ->
                        val tool = if (mode == TaskMode.PROJECT) {
                            val target = requireNotNull(currentProject)
                            check(project.uri?.toString() == target && !queue.projectReserved(target)) {
                                "工程已切换或被任务占用，请稍后重试"
                            }
                            AndroidProjectTools(this@CodingActivity, AndroidProjectTree(applicationContext, Uri.parse(target)), ::line) {}
                        } else CodingWorkspace(this@CodingActivity, directory, report = {})
                        tool.runScript(script, path)
                    }, close = { editScript = false })
                }
                if (showProjectRoster && currentProject != null && pendingApproval == null && agentPrompt == null) {
                    StudioProjectRosterDialog(
                        project.name, project.secondaryProjects, onClose = { showProjectRoster = false },
                        onAdd = {
                            if (canEditProjectRoster && secondaryPickerOwner == null) {
                                secondaryPickerOwner = currentProject
                                try {
                                    chooseSecondary.launch(null)
                                } catch (_: ActivityNotFoundException) {
                                    secondaryPickerOwner = null
                                    rosterError = true
                                    rosterFeedback = "找不到系统文件选择器"
                                }
                            }
                        },
                        primaryOwner = project.uri,
                        onRemove = { root, owner ->
                            if (canEditProjectRoster && owner != null && project.uri == owner) {
                                try {
                                    check(project.secondaryProjects.any { it.sameGrant(root) }) { "工程授权已变化，请重新核对" }
                                    project.removeSecondary(root.id, expectedPrimary = owner)
                                    rosterFeedback = ""
                                } catch (failure: Exception) {
                                    rosterError = true
                                    rosterFeedback = failure.message ?: "无法移除次工程授权"
                                }
                            }
                        },
                        onChoosePrimary = {
                            showProjectRoster = false
                            chooseTree.launch(project.uri)
                        },
                        editable = canEditProjectRoster && secondaryPickerOwner == null,
                        choosePrimaryEnabled = controlsEnabled && secondaryPickerOwner == null,
                        blockedByTask = rosterHasUnfinishedTask,
                        feedback = rosterFeedback, feedbackIsError = rosterError,
                    )
                }
                removal?.let { request ->
                    StudioGrantRemovalDialog(request, onClose = { removal = null }) {
                        removal = null
                        try {
                            project.forget(request)
                            if (request.workspace && mode == TaskMode.NEW_PROJECT) {
                                mode = if (project.uri == null) TaskMode.CODE else TaskMode.PROJECT
                            } else if (mode == TaskMode.PROJECT && project.uri == null) mode = TaskMode.CODE
                        } catch (failure: Exception) {
                            notice = failure.message ?: "移除授权失败，请重试"
                        }
                    }
                }
                // Connection and permission settings are shared, even when viewing another conversation.
                val settingsEditable = !running && activeTask == null
                if (editSettings && pendingApproval == null) StudioSettings(settings, approvalMode, editable = settingsEditable, photo = photo,
                    engine = defaultEngine, saveEngine = { value ->
                        enginePreferences.edit().putString("kind", value.name).apply()
                        defaultEngine = value
                    }, saveApproval = { value ->
                        if (settingsEditable) {
                            approvalPreferences.edit().putString("mode", value.name).apply()
                            approvalMode = value
                        }
                    }, openExtensions = { showExtensionSettings = true },
                    plans = if (BuildConfig.LOCAL_CHATGPT) vault.plans else null,
                    apiKeySettings = vault::loadApiKey, onAccountChange = {
                        StudioProviderSummaryPresentation.clear()
                        settings = vault.load()
                    },
                    submitAfterSettings = submitAfterSettings, openAccessibility = {
                        try { startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        catch (_: android.content.ActivityNotFoundException) { notice = "无法打开无障碍设置" }
                    }, dismiss = ::closeSettings,
                ) { value ->
                    vault.save(value)
                    StudioProviderSummaryPresentation.clear()
                    settings = value
                    notice = ""
                    editSettings = false
                    if (submitAfterSettings) {
                        submitAfterSettings = false
                        submit()
                    }
                }
                if (showExtensionSettings && pendingApproval == null) StudioExtensionSettingsDialog(
                    extensionSettings, settings, editable = settingsEditable,
                    onSave = { value ->
                        extensionVault.save(value)
                        extensionSettings = value
                        showExtensionSettings = false
                    }, onClose = { showExtensionSettings = false }, dismissSettings = ::closeSettings,
                )
                if (editFiles) {
                    if (mode == TaskMode.PROJECT && project.uri != null) {
                        val tree = remember(project.uri) { AndroidProjectTree(this@CodingActivity, requireNotNull(project.uri)) }
                        ProjectEditor(tree, queue, initialPath = editorPath, writable = !projectBusy, onSaved = { change ->
                            if (externalProject.uri == tree.uri) externalProject.rememberApk(null)
                            fileRevision++
                            line(change.summary)
                        }, onClose = { editFiles = false; editorPath = null })
                    } else {
                        val workspace = remember { CodingWorkspace(this@CodingActivity, directory) {} }
                        ProjectEditor(workspace, writable = !reserved, onClose = { editFiles = false })
                    }
                }
                if (showTestsOnly && pendingApproval == null && agentPrompt == null) {
                    StudioTestsOnlyDialog(
                        installStarted = displayedRecord?.run?.projectInstallStarted == true,
                        canApply = testsOnlyTarget != null,
                        onApply = {
                            showTestsOnly = false
                            testsOnlyTarget?.let(::requestTestsOnly)
                        },
                        onClose = { showTestsOnly = false },
                    )
                }
                val shownAgentPrompt = agentPrompt
                if (shownAgentPrompt != null && pendingApproval == null) {
                    val target = activeTestsOnlyTarget?.takeIf { it.changeId == shownAgentPrompt.changeId }
                    Dialog(onDismissRequest = {}, properties = DialogProperties(
                        usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
                        dismissOnBackPress = false, dismissOnClickOutside = false,
                    )) {
                        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), contentAlignment = Alignment.Center) {
                            StudioAgentPrompt(
                                interactions, Modifier.widthIn(max = 640.dp), onCancel = ::cancelTask,
                                onTestsOnly = target?.let {
                                    {
                                        if (interactions.pending.value?.id == shownAgentPrompt.id) {
                                            hideKeyboard()
                                            requestTestsOnly(it)
                                        }
                                    }
                                },
                                installStarted = activeRecord?.run?.projectInstallStarted == true,
                            )
                        }
                    }
                }
                pendingApproval?.let { request ->
                    val target = request.prompt.testsOnlyTarget?.takeIf { it == activeTestsOnlyTarget }
                    StudioApprovalDialog(request.prompt,
                        onAllow = {
                            if (request === pendingApproval && approvalActivityResumed()) request.answer.complete(it.orEmpty())
                        },
                        onDeny = { request.answer.completeExceptionally(ToolApprovalDenied("用户拒绝了本次操作")) },
                        onTestsOnly = target?.let {
                            {
                                if (request === pendingApproval && !request.answer.isCompleted) {
                                    showTestsOnly = false
                                    requestTestsOnly(it)
                                }
                            }
                        },
                        installStarted = activeRecord?.run?.projectInstallStarted == true,
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(TASK_DESTINATION, center)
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
                    val (apk, diagnostics, testReport) = gradleWorker.readResult(result, ::line)
                    unpublishedApk = apk
                    val identity = inspectProjectArtifact(applicationContext, apk)
                    val input = if (archive.isFile) SourceInput.read(archive, listOf(
                        ModelVault(applicationContext).loadApiKey()?.key.orEmpty(), StudioExtensionVault(applicationContext).load().mcpToken)) else null
                    check(externalProject.uri == projectUri) { "所选工程已变更" }
                    queue.library.saveApk(externalProject, null, input, apk, identity, testReport)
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

    override fun onResume() {
        super.onResume()
        // A document activity result is handled before resume. If recreation or
        // an OEM picker lost the result, the new focused workbench is not locked.
        wallpaperFileRequests = emptySet()
        wallpaperController?.setResumed(true)
    }

    override fun onPause() {
        drafts.flush()
        wallpaperController?.setResumed(false)
        interactions.detach()
        super.onPause()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        wallpaperController?.setTopResumed(isTopResumedActivity)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        wallpaperController?.setFocused(hasFocus)
        super.onWindowFocusChanged(hasFocus)
        // Unlocking or returning from a system overlay need not produce another ON_RESUME.
        if (hasFocus) queue.onForegroundOpportunity(this)
    }

    override fun onWindowAttributesChanged(params: WindowManager.LayoutParams) {
        val controller = wallpaperController
        if (controller == null) {
            super.onWindowAttributesChanged(params)
            return
        }
        // Secure/touch/alpha flags can change while focus and theme do not. Fix
        // unsafe combinations before forwarding the latest attributes to WM.
        controller.refresh()
        super.onWindowAttributesChanged(window.attributes)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        wallpaperController?.refresh()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        wallpaperController?.refresh()
    }

    // AndroidX SAF launchers (including the text/skill pickers) call this same
    // Activity boundary. Do not change their intents or result routing.
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        val privatePicker = requestCode >= 0 && when (intent.action) {
            Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_OPEN_DOCUMENT_TREE,
            Intent.ACTION_CREATE_DOCUMENT, Intent.ACTION_GET_CONTENT -> true
            else -> false
        }
        if (privatePicker) {
            wallpaperController?.offer(null)
            wallpaperFileRequests = wallpaperFileRequests + requestCode
        }
        try {
            super.startActivityForResult(intent, requestCode, options)
        } catch (failure: RuntimeException) {
            if (privatePicker) wallpaperFileRequests = wallpaperFileRequests - requestCode
            throw failure
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        try {
            super.onActivityResult(requestCode, resultCode, data)
        } finally {
            if (requestCode in wallpaperFileRequests) wallpaperFileRequests = wallpaperFileRequests - requestCode
        }
    }

    private fun launchWallpaperPermission(launch: () -> Unit) {
        wallpaperController?.offer(null)
        wallpaperPermissionPrompt = true
        try { launch() }
        catch (failure: RuntimeException) {
            wallpaperPermissionPrompt = false
            throw failure
        }
    }

    private fun enqueue(
        title: String, mode: TaskMode, kind: RunKind,
        attachments: StudioTurnAttachments = StudioTurnAttachments(), displayed: StudioTaskRecord? = null,
        releaseBuild: Boolean = false, primaryOnly: Boolean = false,
    ): Boolean {
        val submitted = try {
            val model = settings.takeIf { kind == RunKind.MODEL }
            val scope = if (model != null) requireNotNull(projectTaskScope(mode, model)) else
                StudioTaskScope(mode, externalProject.uri?.toString()?.takeIf { mode == TaskMode.PROJECT }, "", "")
            val text = redactTaskText(title, model?.keyForRedaction(vault::loadApiKey).orEmpty())
            val record = nextStudioTurn(scope, text, displayed)
            val name = when (mode) {
                TaskMode.PROJECT -> externalProject.name
                TaskMode.NEW_PROJECT -> externalProject.workspaceName
                else -> "Kotlin / Java 工作区"
            }
            val limits = getSharedPreferences("studio-budget", MODE_PRIVATE)
            val run = StudioRun(kind, name, approvalMode, limits.getInt("requests", 48),
                limits.getInt("minutes", 30), limits.getInt("repairs", 3),
                deviceAssistant = kind == RunKind.MODEL && readNewTaskDeviceAssistant(this),
                engine = if (kind == RunKind.MODEL) defaultEngine else AgentEngineKind.CODEX, releaseBuild = releaseBuild)
            try {
                queue.submit(record.copy(run = run, hasTurnAttachments = !attachments.isEmpty), attachments, primaryOnly = primaryOnly)
            } catch (failure: Exception) {
                // register() publishes this fresh turn ID before attempting to start the service.
                // Do not release an accepted snapshot if that subsequent step fails.
                val accepted = queue.records.value.firstOrNull { it.changeId == record.changeId } ?: throw failure
                notice = "任务已入队，启动遇到问题，请到任务列表查看"
                accepted
            }
        } catch (e: Exception) {
            notice = "无法提交任务 · ${e.message}"
            return false
        }
        // From this point on the queue owns any snapshot, even if refreshing the UI fails.
        if (kind == RunKind.MODEL) saf.draft.handOff()
        savedTask = submitted
        try { showSavedProjectSession(submitted) }
        catch (_: Exception) { notice = "任务已提交，请到任务列表查看" }
        return true
    }

    private fun projectTaskScope(mode: TaskMode, provider: ProviderSettings): StudioTaskScope? {
        val target = when (mode) {
            TaskMode.PROJECT -> externalProject.uri?.toString() ?: return null
            TaskMode.NEW_PROJECT -> externalProject.workspaceUri?.toString() ?: return null
            TaskMode.CODE -> null
            else -> return null
        }
        return StudioTaskScope(mode, target, provider.responsesUrl.toString(), provider.model, provider.chatGpt?.profileId)
    }

    private fun showSavedProjectSession(record: StudioTaskRecord) {
        val savedLog = sessionSummary.getString("log-change", null)
        val legacyLog = savedLog == null && latestProjectUri == record.scope.target && latestTitle == displayText(record.task)
        output = when {
            record.run != null -> record.displayTaskLog()
            record.changeId == savedLog || legacyLog -> lastTrace
            else -> ""
        }
        savedTask = record
        latestTitle = displayText(record.task)
        latestReply = if (record.status == StudioTaskStatus.COMPLETED) displayText(record.reply().orEmpty()) else ""
        latestMode = record.scope.mode
        latestProjectUri = record.scope.target
    }

    private fun hasCalendarPermissions() =
        calendarPermissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @Composable
    private fun selectedName(uri: Uri?, fallback: String): StudioAttachmentName = key(uri) {
        val name by produceState(StudioAttachmentName.pending(fallback)) {
            if (uri != null) value = withContext(Dispatchers.IO) {
                StudioAttachmentName.read(fallback) { SelectedDocument.displayNameOrNull(contentResolver, uri) }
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
            launchWallpaperPermission { calendarPermissionLauncher.launch(calendarPermissions) }
            withTimeoutOrNull(90_000) { reply.await() } ?: false
        } finally {
            calendarPermissionReply = null
            wallpaperPermissionPrompt = false
        }
    }

    private fun approvalActivityResumed() = !isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    @androidx.annotation.MainThread
    internal fun invalidateApprovalForScopeChange(changeId: String, attempt: Int) {
        val request = pendingApproval ?: return
        if (request.prompt.testsOnlyTarget == StudioTestScopeApprovalTarget(changeId, attempt)) {
            request.answer.completeExceptionally(StudioTaskScopeChanged())
        }
    }

    internal suspend fun requestApproval(prompt: StudioApprovalPrompt): String? = withContext(Dispatchers.Main.immediate) {
        check(interactions.pending.value == null) { "请先完成当前对话的提问或计划审阅" }
        if (!approvalActivityResumed()) throw TaskHold(RunPhase.WAITING, "请返回 AAH 前台批准操作")
        check(pendingApproval == null) { "已有操作正在等待审批" }
        val request = PendingApproval(prompt, CompletableDeferred())
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                request.answer.completeExceptionally(TaskHold(RunPhase.WAITING, "已离开 AAH，请重新确认"))
            }
        }
        lifecycle.addObserver(observer)
        wallpaperController?.offer(null)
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

    private fun displayText(text: String) = redactTaskText(text).take(STUDIO_PREVIEW_CHARS)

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
