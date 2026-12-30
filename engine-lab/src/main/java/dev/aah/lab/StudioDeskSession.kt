package dev.aah.lab

import androidx.compose.ui.res.stringResource
import android.text.format.Formatter
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioSession(
    mode: TaskMode,
    project: ProjectSession,
    title: String,
    output: String,
    reply: String,
    running: Boolean,
    task: String,
    changeTask: (String) -> Unit,
    controlsEnabled: Boolean,
    model: String?,
    engine: AgentEngineKind,
    resources: List<StudioProjectAction>,
    tools: List<StudioProjectAction>,
    attachments: @Composable () -> Unit,
    onSettings: () -> Unit,
    onRun: () -> Boolean,
    onCancel: () -> Unit,
    onChangeRequirements: (() -> Unit)?,
    onArtifact: () -> Unit,
    onSource: (String?) -> Unit,
    onCreate: () -> Unit,
    onOpen: () -> Unit,
    onBuild: () -> Unit,
    onWorkspace: () -> Unit,
    record: StudioTaskRecord?,
    journal: ProjectChangeJournal,
    revision: Int,
    wide: Boolean,
    onReview: () -> Unit,
    inputFocus: FocusRequester,
    quote: StudioMessage?,
    changeQuote: (StudioMessage?) -> Unit,
    draftKey: String,
    focusDraft: () -> Unit,
    live: StudioLiveSnapshot? = null,
    conversationStore: StudioTaskStore? = null,
    progress: @Composable () -> Unit,
) {
    val projectUri = project.uri?.takeIf { mode == TaskMode.PROJECT }
    val blank = title.isBlank() && output.isBlank() && !running
    val files = rememberStudioFiles(projectUri?.takeUnless { blank }, record, journal, running, revision)
    val scroll = key(mode, record?.sessionId, record?.changeId, title) { rememberScrollState() }
    val liveSnapshot = if (LocalStudioActive.current) live else null
    val active = LocalStudioActive.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val historySource = remember(record?.scope, record?.sessionId, record?.changeId, conversationStore) {
        if (record != null && conversationStore != null && (record.run == null || record.run.kind == RunKind.MODEL))
            StudioConversationSource(conversationStore, record.scope, record.sessionId, record.changeId)
        else null
    }
    val reader = rememberStudioReader(historySource, draftKey)
    val actionsFor: (String?, StudioMessage) -> StudioMessageUiActions? = { turn, source ->
        if (!active) null else {
            val mark = turn?.let { StudioBookmark(it, source.fromUser) }
            StudioMessageUiActions(source.copy(sourceTurn = turn), hasDraft = task.isNotEmpty() || quote != null,
                bookmarked = mark != null && reader?.bookmarks?.items?.contains(mark) == true,
                onBookmark = if (reader == null || mark == null) null else { saved -> reader.bookmarks.set(mark, saved) },
                onOpen = { focus.clearFocus(); keyboard?.hide() },
                onQuote = if (!controlsEnabled) null else { fragment -> changeQuote(fragment); focusDraft() },
                onEdit = if (!controlsEnabled || !source.fromUser) null else { original ->
                    changeQuote(null); changeTask(original); focusDraft()
                })
        }
    }
    var workExpanded by remember(record?.changeId) { mutableStateOf(false) }
    val workReader = remember(historySource) { historySource?.let { it.workReader(it.changeId) } }
    var retry by remember(historySource) { mutableIntStateOf(0) }
    val replyLoad = StudioSavedConversationReply(historySource, record?.status == StudioTaskStatus.COMPLETED, retry)
    val savedReply = replyLoad?.page
    var readingArchive by remember(historySource) { mutableStateOf(!reader?.cursors.isNullOrEmpty()) }
    var showBookmarks by rememberSaveable(draftKey, active) { mutableStateOf(false) }
    val openBookmarks: (() -> Unit)? = if (reader == null || !active) null else ({
        focus.clearFocus()
        keyboard?.hide()
        showBookmarks = true
    })
    if (showBookmarks && reader != null && historySource != null) {
        StudioBookmarkDialog(historySource, reader.bookmarks, dismiss = { showBookmarks = false }) { row ->
            showBookmarks = false
            readingArchive = true
            reader.locate(row)
        }
    }
    StudioFollowConversation(scroll, running && liveSnapshot != null && !workExpanded && !readingArchive &&
        reader?.restoring != true)
    var selected by rememberSaveable(projectUri, record?.changeId, title) { mutableStateOf<String?>(null) }
    var closed by rememberSaveable(projectUri, record?.changeId, title) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val compact = maxHeight < 400.dp
        val short = maxHeight < 208.dp
        val visual = LocalStudioVisuals.current
        // A narrow desk tab clips at the edge of its content. Reserve just the outer ink
        // strokes; the phone already has gutters and the compact toolbar keeps its width.
        val gutter = when {
            !wide -> if (short) 8.dp else 16.dp
            !short && visual.mode == StudioThemeMode.SKETCHBOOK && !visual.highContrast -> 6.dp
            else -> 0.dp
        }
        val split = wide && maxWidth >= 750.dp && maxHeight >= 310.dp
        val preview = if (split && !closed && !running) {
            selected?.takeIf { it in files.paths } ?: files.featured
        } else null
        Row(Modifier.widthIn(max = if (preview != null) 1340.dp else if (wide) 740.dp else 536.dp)
            .fillMaxSize().padding(horizontal = gutter),
            horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                StudioConversationViewport(
                    modifier = Modifier.fillMaxWidth().weight(1f), scroll = scroll, blank = blank,
                    reader = reader,
                    update = if (running) StudioReplyUpdate(true, liveSnapshot?.text.orEmpty(), liveSnapshot?.requestId)
                    else StudioReplyUpdate(false, savedReply ?: reply, awaitingSavedReply = historySource != null &&
                        record?.status == StudioTaskStatus.COMPLETED && savedReply == null),
                    onReturnToLatest = { readingArchive = false },
                ) {
                    if (blank && !short) {
                        StudioStart(mode, project, controlsEnabled, compact, wide,
                            onCreate, onOpen, onFiles = { onSource(null) }, onBuild, onWorkspace)
                    }
                    if (!blank && historySource != null && reader != null) {
                        StudioHistoricalConversation(historySource, reader, actionsFor) { readingArchive = true }
                        if (reader.unreadTurn == reader.latest) StudioUnreadDivider()
                    }
                    if (title.isNotBlank()) key(title, record?.changeId) {
                        val question = remember(title, record?.task) {
                            studioActionMessage(title, fromUser = true, fullText = record?.task)
                        }
                        Box(reader?.anchor(reader.latest) ?: Modifier) {
                            StudioPrompt(title, question?.let { actionsFor(record?.changeId, it) }, reader, record?.changeId)
                        }
                    }
                    StudioTestsOnlyStatus(record?.run)
                    StudioTaskProjectSummary(record)
                    key(record?.changeId, record?.run?.attempt, title) {
                        StudioTaskResult(title, output, reply, running, record, liveSnapshot, workExpanded,
                            { workExpanded = it }, workReader, savedReply = savedReply,
                            awaitingRecord = replyLoad != null, reader = reader,
                            actionsFor = { actionsFor(record?.changeId, it) })
                        if (replyLoad?.unavailable == true) {
                            TextButton(onClick = { retry++ }) { Text("完整回复读取失败，重试") }
                        } else if (replyLoad != null && savedReply == null) {
                            Text("正在读取完整回复…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    progress()
                    if (!blank && projectUri != null && !running) {
                        val apk = project.apk
                        if (apk != null && title.isNotBlank()) {
                            val currentBuild = (apk.changeId != null && apk.changeId == record?.changeId) ||
                                (title.startsWith("本机构建 APK · ") && generatedApkOutput(output))
                            // The desk only navigates to Build; the phone opens project-specific actions.
                            StudioArtifactCard(project, onArtifact, current = currentBuild, enabled = wide || controlsEnabled)
                        }
                        StudioProjectFileLinks(files, controlsEnabled, preview, onReview) { path ->
                            if (split && path.hasOfflinePreview) {
                                selected = path
                                closed = false
                            } else onSource(path)
                        }
                    }
                    // Keep the input and send controls reachable in very short windows.
                    if (short) StudioUsageStrip(record)
                }
                if (!short) StudioUsageStrip(record)
                key(draftKey) {
                    StudioComposer(task, changeTask, mode, controlsEnabled, running, resources, tools, attachments,
                        onRun, onCancel, onChangeRequirements, model, engine, onSettings, short, blank, inputFocus,
                        quote, { changeQuote(null) }, openBookmarks, reader?.bookmarks?.items?.size ?: 0,
                        Modifier.padding(top = if (short) 0.dp else 6.dp,
                            bottom = if (short) 2.dp else if (wide) 16.dp else 6.dp))
                }
            }
            if (preview != null && projectUri != null) {
                StudioPreviewPane(projectUri, preview, revision, onClose = { closed = true },
                    onEdit = { onSource(preview) }, enabled = controlsEnabled,
                    modifier = Modifier.weight(.91f).fillMaxHeight().padding(bottom = 12.dp))
            }
        }
    }
}

@Composable
private fun StudioTaskResult(
    title: String, output: String, reply: String, running: Boolean, record: StudioTaskRecord?,
    live: StudioLiveSnapshot?, workExpanded: Boolean, setWorkExpanded: (Boolean) -> Unit,
    readWorkPage: StudioWorkPageReader? = null,
    savedReply: String? = null,
    awaitingRecord: Boolean,
    reader: StudioConversationReader?,
    actionsFor: (StudioMessage) -> StudioMessageUiActions?,
) {
    val trace = remember(output, title, reply) {
        val withoutPrompt = if (title.isBlank()) output else output.removePrefix("$title\n")
        if (reply.isBlank()) withoutPrompt.trim()
        else ("\n" + withoutPrompt).replace("\n$reply\n", "\n").trim()
    }
    if (record != null && title.isNotBlank()) key(record.changeId) {
        record.run?.let { StudioCalendarResults(it) }
    }
    val response = remember(record?.run?.kind, record?.phase, title, reply, running, trace) {
        when {
            record?.run?.kind == RunKind.BUILD && record.phase == RunPhase.DONE ->
                localBuildReply(trace, generated = true, customSigning = record.run?.releaseBuild == true)
            record == null && reply.isBlank() && !running && title.startsWith("本机构建 APK · ") ->
                localBuildReply(trace, generated = generatedApkOutput(trace))
            else -> reply
        }
    }
    val work = if (title.isNotBlank()) record.publicWorkForConversation(live) else emptyList()
    if (record != null && title.isNotBlank()) {
        val saved = StudioSavedWorkExists(record.changeId, readWorkPage, work.isNotEmpty())
        if (work.isNotEmpty() || saved)
            StudioPublicWorkRecordCard(record.changeId, work, workExpanded, setWorkExpanded,
                readPage = readWorkPage, knownSavedWork = saved, actualAttempt = record.run?.attempt)
    }
    val incoming = live?.text?.takeIf { running && it.isNotBlank() }
    val isLiveReply = incoming != null
    // Compose can coalesce a request ending and its replacement into a single nonempty update.
    // Key the draft independently so the progress dialog and its rows do not reset with a request.
    val visibleReply = if (incoming != null) {
        key(record?.changeId, record?.run?.attempt, live?.requestId) { studioBatchedReply(incoming) }
    } else savedReply ?: response
    if (visibleReply.isNotBlank()) {
        if (reader?.initial?.pendingReply == true && reader.initial.seen == reader.latest && !running) {
            StudioUnreadDivider()
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            DeskBrandMark(24.dp)
            Column(Modifier.weight(1f).bookmarkTarget(reader, record?.changeId, false).studioPhotoBacking(12.dp, 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (isLiveReply) {
                    StudioReplyAuthor(reader, record?.changeId)
                    key(record?.changeId, record?.run?.attempt, live?.requestId) { StudioLiveReply(visibleReply) }
                } else {
                    val message = remember(response, savedReply, awaitingRecord) {
                        studioActionMessage(response, fromUser = false, fullText = savedReply, awaitingRecord = awaitingRecord)
                    }
                    val actions = message?.let(actionsFor)
                    StudioReplyAuthor(reader, record?.changeId, actions)
                    StudioArchivedReply(message?.text ?: visibleReply, reader, record?.changeId, actions)
                }
            }
        }
    }
    if (trace.isBlank() && !running && record != null && record.status != StudioTaskStatus.COMPLETED) {
        Text(calendarStatusText(LocalResources.current, record.endNote ?: when (record.status) {
            StudioTaskStatus.CANCELLED -> "任务已取消"
            StudioTaskStatus.FAILED -> "任务失败"
            else -> "任务已中断"
        }), Modifier.background(LocalStudioVisuals.current.readingPanel, MaterialTheme.shapes.small),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
    if (trace.isNotBlank() || (running && work.isEmpty())) {
        StudioExecutionRecord(trace, running, record)
    }
}

private val LocalBuildJUnit = Regex("Tests run: (\\d+), Failures: (\\d+)")

private val LocalFailureCase = Regex("""([^(]+)\(([^)]+)\):.*""")

internal fun StudioTaskRecord.displayTaskNote(fallback: String): String {
    val note = endNote ?: fallback
    if (phase != RunPhase.FAILED || (run?.kind != RunKind.BUILD && run?.kind != RunKind.TEST) ||
        run.log.isBlank() || !note.startsWith("JUnit ")) return note
    val lines = note.lines()
    if (!lines.first().endsWith(" (isolated Android process)")) return note
    val summary = localBuildReply(lines.getOrNull(1).orEmpty(), generated = false)
    if (summary.isBlank()) return note
    val failure = LocalFailureCase.matchEntire(lines.getOrNull(2).orEmpty()) ?: return note
    val (method, type) = failure.destructured
    return "$summary\n" + type.substringAfterLast('.') + "." + method
}

// A failed local run records the test report, then the queue records a bounded copy.
private val LocalJUnitHeader = Regex(
    """(?m)^(?:compile_test · )?(JUnit [^\n]+ \(isolated Android process\)\nTests run: \d+, Failures: \d+)"""
)
private val LocalBuildAttempt = Regex("""第 \d+ 次执行""")

private fun withoutRepeatedTestFailure(attempt: String): String {
    val reports = LocalJUnitHeader.findAll(attempt).toList().takeLast(2)
    if (reports.size != 2) return attempt
    val start = reports.first().groups[1]!!.range.first
    val second = reports.last().range.first
    val original = attempt.substring(start, second).removeSuffix("\n")
    if (original.lineSequence().any(LocalBuildAttempt::matches)) return attempt
    val copy = original.take(STUDIO_FAILURE_LIMIT) + "\n"
    return if (attempt.length - second == copy.length && attempt.endsWith(copy)) attempt.take(second) else attempt
}

internal fun StudioTaskRecord.displayTaskLog(): String {
    val state = run ?: return endNote.orEmpty()
    val log = state.log
    val note = endNote ?: state.reason
    // The task store may have shortened the same queue reason again for endNote.
    val recorded = state.reason.takeIf { it.startsWith(note) } ?: note
    val appendNote = note.isNotBlank() && log != "$recorded\n" && !log.endsWith("\n$recorded\n")
    val body = if (state.kind != RunKind.MODEL && log.contains("JUnit ")) {
        val boundary = "$STUDIO_RETRY_NOTE\n"
        log.split(boundary).joinToString(boundary, transform = ::withoutRepeatedTestFailure)
    } else log
    return if (appendNote) body + note else body
}

internal fun localBuildReply(trace: String, generated: Boolean, customSigning: Boolean? = null): String {
    val tests = trace.lineSequence().map { it.trim() }
        .lastOrNull { LocalBuildJUnit.matches(it) || LocalBuildAttempt.matches(it) }
        ?.let(LocalBuildJUnit::matchEntire)
    val count = tests?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val failed = tests?.groupValues?.get(2)?.toIntOrNull() ?: 0
    val apk = if (customSigning ?: signedApkTrace(trace)) "签名 APK" else "调试 APK"
    return when {
        failed > 0 && count == failed -> "$failed 项测试失败。"
        failed > 0 -> "$count 项测试中有 $failed 项失败。"
        generated && count > 0 -> "$count 项测试通过，已生成$apk。"
        generated -> "已生成$apk。"
        else -> ""
    }
}

private const val debugApkLine = "已生成调试 APK · "
private const val signedApkLine = "已生成签名 APK · "

/** 产物行有两种措辞：未导入自有密钥的调试包与导入自有密钥后的签名包，两者都算构建成功。 */
private fun artifactLine(line: String): Boolean =
    line.startsWith(debugApkLine) || line.startsWith(signedApkLine)

/** 桌面只认输出的最后一行：它要么是产物行，要么这次构建没成。 */
internal fun generatedApkOutput(output: String): Boolean =
    artifactLine(output.trimEnd().substringAfterLast('\n'))

/** 回执措辞跟随实际签名方式：只有导入自有密钥构建的包才叫签名 APK。 */
internal fun signedApkTrace(trace: String): Boolean =
    trace.lineSequence().map { it.trim() }.lastOrNull(::artifactLine)?.startsWith(signedApkLine) == true

@Composable
private fun StudioExecutionRecord(trace: String, running: Boolean, record: StudioTaskRecord?) {
    val colors = MaterialTheme.colorScheme
    val recent = remember(trace) { trace.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty() }
    val phase = record?.phase
    val failed = phase == RunPhase.FAILED || recent.startsWith("任务失败") || recent.startsWith("任务未获批准")
    var reading by rememberSaveable { mutableStateOf(false) }
    val status = phase?.title ?: if (running) "运行中" else "执行记录"
    val stepId = record?.run?.stepProjectId
    val stepProject = record?.projects?.let { projects ->
        (listOf(projects.primary) + projects.secondary).firstOrNull { it.id == stepId }
    }
    val detail = when {
        running -> record?.run?.step?.takeIf { it.isNotBlank() } ?: recent
        phase != null && phase != RunPhase.DONE -> record.displayTaskNote(recent)
        phase == RunPhase.DONE && record?.run?.reason == CALENDAR_BLOCKED_COMPLETION -> CALENDAR_BLOCKED_COMPLETION
        else -> ""
    }
    val action = if (trace.isBlank()) Modifier else Modifier.studioControl(
        MaterialTheme.shapes.medium, pressedScale = .985f, onClickLabel = "查看执行日志",
    ) { reading = true }
    val backing = if (failed) LocalStudioVisuals.current.readingPanel else Color.Transparent
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(backing, MaterialTheme.shapes.medium)
        .then(action).padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        StudioMark(if (failed) StudioSymbol.Warning else if (phase == RunPhase.DONE) StudioSymbol.Check
            else StudioSymbol.Terminal, Modifier.size(18.dp), if (failed) colors.error else colors.primary)
        Column(Modifier.weight(1f)) {
            Text(status, style = MaterialTheme.typography.labelLarge, color = if (failed) colors.error else colors.onSurface)
            if (stepProject != null) {
                val role = if (stepProject.id == record?.projects?.primary?.id) "主工程" else "次工程"
                Text("步骤工程 · $role · ${stepProject.studioTaskLabel()}",
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
            }
            if (detail.isNotBlank() && detail != status) Text(calendarStatusText(LocalResources.current, detail), color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium, maxLines = if (failed) 4 else 2, overflow = TextOverflow.Ellipsis)
        }
        if (trace.isNotBlank()) {
            Text("日志", color = colors.primary, style = MaterialTheme.typography.labelLarge)
            StudioMark(StudioSymbol.Chevron, Modifier.size(14.dp), colors.onSurfaceVariant)
        }
    }
    if (reading) StudioTextDialog("执行日志", StudioSymbol.Terminal, calendarStatusText(LocalResources.current, trace), follow = running) { reading = false }
}

// Null puts attachments above the input. In very short windows preserve a single line of controls.
internal fun compactAttachmentWidth(width: Dp, height: Dp, hasTools: Boolean, hasChangeRequirements: Boolean = false): Dp? {
    // 48 dp each: add, send, optional tools, optional live requirements.
    val available = width - (96 + (if (hasTools) 48 else 0) + (if (hasChangeRequirements) 48 else 0)).dp
    val budget = available - 112.dp
    if (budget < 96.dp && height >= 112.dp) return null
    return budget.coerceIn(48.dp, 132.dp)
}

// Leave one 48 dp target each for the draft and any inline attachment in a single-row composer.
internal fun directCompactRequirementsAction(width: Dp, hasTools: Boolean): Boolean =
    width >= (if (hasTools) 288.dp else 240.dp)

@Composable
private fun StudioComposer(
    task: String,
    changeTask: (String) -> Unit,
    mode: TaskMode,
    controlsEnabled: Boolean,
    running: Boolean,
    resources: List<StudioProjectAction>,
    tools: List<StudioProjectAction>,
    attachments: @Composable () -> Unit,
    onRun: () -> Boolean,
    onCancel: () -> Unit,
    onChangeRequirements: (() -> Unit)?,
    model: String?,
    engine: AgentEngineKind,
    onSettings: () -> Unit,
    short: Boolean,
    blank: Boolean,
    inputFocus: FocusRequester,
    quote: StudioMessage?,
    clearQuote: () -> Unit,
    openBookmarks: (() -> Unit)?,
    bookmarkCount: Int,
    modifier: Modifier,
) {
    val fieldDescription = stringResource(R.string.studio_home_task_input)
    val changeDescription = stringResource(R.string.studio_home_edit_task)
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val canSend = controlsEnabled && !running && task.isNotBlank()
    var field by remember { mutableStateOf(TextFieldValue(task, TextRange(task.length))) }
    val promptEnabled = controlsEnabled && LocalStudioActive.current
    var showPrompts by rememberSaveable(promptEnabled, mode) { mutableStateOf(false) }
    val openPrompts = {
        focus.clearFocus()
        keyboard?.hide()
        showPrompts = true
    }
    if (showPrompts && promptEnabled) {
        StudioPromptLibraryDialog(task, onDismiss = { showPrompts = false }) { next ->
            field = TextFieldValue(next, TextRange(next.length))
            changeTask(next)
            showPrompts = false
        }
    }
    var focused by remember { mutableStateOf(false) }
    val stroke by animateColorAsState(if (focused) visual.composerFocus else visual.composerBorder,
        tween(150), label = "composer outline")
    fun send(): Boolean {
        if (!canSend) return false
        focus.clearFocus()
        keyboard?.hide()
        return onRun()
    }
    val sendButton: @Composable () -> Unit = {
        val haptics = rememberStudioActionHaptics(canSend && model != null, mode)
        val action = when {
            running -> stringResource(R.string.studio_home_cancel_task)
            model == null -> stringResource(R.string.studio_home_connect_send)
            mode == TaskMode.NEW_PROJECT -> stringResource(R.string.studio_home_create_project)
            else -> stringResource(R.string.studio_home_send)
        }
        StudioIconButton(
            if (running) StudioSymbol.Stop else StudioSymbol.Send, action,
            when { running -> colors.error; canSend -> visual.onAction; else -> visual.composerMuted },
            when { running -> colors.errorContainer; canSend -> visual.action; else -> colors.surfaceContainer },
            onClick = {
                if (running) onCancel()
                else if (send()) haptics?.claim()?.invoke()
            },
            enabled = running || canSend, modifier = Modifier.studioActionTouch(haptics),
            rim = if (canSend) visual.actionBorder else Color.Transparent,
        )
    }
    val shape = when (visual.mode) {
        StudioThemeMode.MIST -> RoundedCornerShape(18.dp)
        StudioThemeMode.SKETCHBOOK -> MaterialTheme.shapes.large
        else -> RoundedCornerShape(24.dp)
    }
    Surface(
        modifier.fillMaxWidth().studioInkFrame(shape, hatched = blank && !short),
        shape = shape,
        color = visual.composer,
        contentColor = colors.onSurface,
        border = BorderStroke(if (focused && visual.mode == StudioThemeMode.SKETCHBOOK) 2.dp else 1.dp, stroke),
        shadowElevation = when {
            visual.mode == StudioThemeMode.SKETCHBOOK || visual.mode == StudioThemeMode.MIST -> 0.dp
            focused -> 3.dp
            else -> 1.dp
        },
    ) {
        BoxWithConstraints(Modifier.padding(horizontal = 6.dp, vertical = if (short) 2.dp else 5.dp)) {
            val directChange = onChangeRequirements?.takeIf { !short || directCompactRequirementsAction(maxWidth, tools.isNotEmpty()) }
            val actions = if (onChangeRequirements != null && directChange == null) {
                listOf(StudioProjectAction(StudioSymbol.Edit, changeDescription, run = onChangeRequirements)) + tools
            } else tools
            val inline = if (short) compactAttachmentWidth(
                maxWidth, maxHeight, actions.isNotEmpty(), hasChangeRequirements = directChange != null,
            ) else null
            val width = maxWidth / LocalDensity.current.fontScale
            val directPrompts = !short && width >= 300.dp && directChange == null
            // Keep this choice available if closing the keyboard expands the toolbar.
            val promptLabel = stringResource(R.string.studio_home_prompts)
            val bookmarkLabel = stringResource(R.string.studio_home_bookmarks)
            val additions = buildList {
                addAll(resources)
                add(StudioProjectAction(StudioSymbol.Bookmark, promptLabel, startsGroup = true, run = openPrompts))
                if (openBookmarks != null) add(StudioProjectAction(StudioSymbol.Star, bookmarkLabel, run = openBookmarks))
            }
            val toolbarHeight = if (short) 0.dp else 48.dp
            val attachmentScroll = rememberScrollState()
            val compactQuote = inline != null && maxHeight < 120.dp
            Column {
                if (quote != null && !compactQuote) QuotePreview(quote, clearQuote)
                if (inline == null) Row(Modifier.fillMaxWidth().horizontalScroll(attachmentScroll)) { attachments() }
                Box(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    Row(Modifier.fillMaxWidth().padding(bottom = toolbarHeight), verticalAlignment = Alignment.CenterVertically) {
                        if (short) Spacer(Modifier.width(48.dp))
                        if (inline != null) Row(Modifier.widthIn(max = inline).horizontalScroll(attachmentScroll)) {
                            if (quote != null && compactQuote) {
                                StudioIconButton(StudioSymbol.Quote, stringResource(R.string.studio_quote_remove), tint = colors.primary,
                                    fill = colors.primaryContainer, onClick = clearQuote)
                            }
                            attachments()
                        }
                        BasicTextField(
                            value = if (field.text == task) field else TextFieldValue(task, TextRange(task.length)),
                            onValueChange = {
                                field = it
                                if (it.text != task) changeTask(it.text)
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).focusRequester(inputFocus).onFocusChanged { focused = it.hasFocus }
                                .semantics { contentDescription = fieldDescription },
                            enabled = controlsEnabled,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                            maxLines = if (short) 2 else 5,
                            cursorBrush = SolidColor(colors.primary),
                            decorationBox = { input ->
                                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .padding(horizontal = if (short) 4.dp else 12.dp, vertical = 9.dp),
                                    contentAlignment = Alignment.CenterStart) {
                                    if (task.isEmpty()) {
                                        Text(when (mode) {
                                            TaskMode.NEW_PROJECT -> stringResource(R.string.studio_home_hint_android)
                                            TaskMode.PROJECT -> stringResource(R.string.studio_home_hint_project)
                                            else -> stringResource(R.string.studio_home_hint_code)
                                        }, style = MaterialTheme.typography.bodyLarge, color = visual.composerMuted,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    input()
                                }
                            },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { send() }),
                        )
                        if (short) Spacer(Modifier.width((48 +
                            (if (actions.isNotEmpty()) 48 else 0) + (if (directChange != null) 48 else 0)).dp))
                    }
                    // Both menu anchors stay attached when opening a sheet dismisses the IME.
                    val anchor = if (short) Alignment.Center else Alignment.BottomCenter
                    Row(Modifier.fillMaxWidth().align(anchor), verticalAlignment = Alignment.CenterVertically) {
                        StudioActionMenu(additions, controlsEnabled) { state, open ->
                            StudioIconButton(StudioSymbol.Plus, stringResource(R.string.studio_home_add_attachment), tint = visual.composerMuted,
                                onClick = open, enabled = controlsEnabled, modifier = state)
                        }
                        if (short) Spacer(Modifier.weight(1f)) else Box(Modifier.weight(1f)) {
                            val label = when {
                                model == null -> stringResource(R.string.studio_home_connect)
                                width < 376.dp -> engine.title
                                else -> "${engine.title} · $model"
                            }
                            Row(
                                Modifier.heightIn(min = 48.dp)
                                    .semantics { if (model != null && width < 376.dp) stateDescription = model }
                                    .studioControl(MaterialTheme.shapes.medium, enabled = controlsEnabled, onClickLabel = stringResource(R.string.studio_home_model_settings)) {
                                        focus.clearFocus()
                                        keyboard?.hide()
                                        onSettings()
                                    }.padding(horizontal = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val tint = when {
                                    !controlsEnabled -> colors.onSurface.copy(alpha = .38f)
                                    model == null -> colors.primary
                                    else -> visual.composerMuted
                                }
                                if (model == null) StudioMark(StudioSymbol.Key, Modifier.size(17.dp), tint)
                                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, color = tint,
                                    style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        if (directPrompts && openBookmarks != null && width >= 530.dp) {
                            StudioToolAction(if (bookmarkCount == 0) StudioSymbol.Star else StudioSymbol.StarFilled,
                                if (bookmarkCount == 0) stringResource(R.string.studio_home_bookmarks_short) else stringResource(R.string.studio_home_bookmarks_count, bookmarkCount), action = openBookmarks)
                        }
                        if (directPrompts) {
                            if (width >= 420.dp) StudioToolAction(StudioSymbol.Bookmark, stringResource(R.string.studio_home_prompts_short),
                                enabled = promptEnabled, action = openPrompts)
                            else StudioIconButton(StudioSymbol.Bookmark, stringResource(R.string.studio_home_prompts), tint = visual.composerMuted,
                                enabled = promptEnabled, onClick = openPrompts)
                        }
                        if (actions.isNotEmpty()) StudioActionMenu(actions, controlsEnabled) { state, open ->
                            if (!short && width > 298.dp) {
                                Row(state.heightIn(min = 48.dp)
                                    .studioControl(MaterialTheme.shapes.medium, enabled = controlsEnabled, onClick = open)
                                    .padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                                    val tint = if (controlsEnabled) visual.composerMuted else colors.onSurface.copy(alpha = .38f)
                                    StudioMark(StudioSymbol.Terminal, Modifier.size(18.dp), tint)
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.studio_home_tools), color = tint, style = MaterialTheme.typography.labelLarge)
                                }
                            } else StudioIconButton(StudioSymbol.Terminal, stringResource(R.string.studio_home_tools), tint = visual.composerMuted,
                                enabled = controlsEnabled, onClick = open, modifier = state)
                        }
                        if (directChange != null) {
                            if (!short && width >= 292.dp) {
                                Row(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .semantics { contentDescription = changeDescription }
                                    .studioControl(MaterialTheme.shapes.medium, onClick = directChange)
                                    .padding(horizontal = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    StudioMark(StudioSymbol.Edit, Modifier.size(17.dp), colors.primary)
                                    Text(stringResource(R.string.studio_home_edit_task_short), color = colors.primary, style = MaterialTheme.typography.labelLarge)
                                }
                            } else StudioIconButton(StudioSymbol.Edit, changeDescription,
                                tint = colors.primary, onClick = directChange)
                        }
                        sendButton()
                    }
                }
            }
        }
    }
}

@Composable
internal fun StudioArtifactCard(project: ProjectSession, onClick: () -> Unit, current: Boolean = false, enabled: Boolean = true) {
    val artifact = project.apk ?: return
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.large
    val interactions = remember { MutableInteractionSource() }
    Surface(
        onClick = onClick, enabled = enabled, interactionSource = interactions,
        modifier = Modifier.fillMaxWidth().studioFocusRing(interactions, shape, enabled).alpha(if (enabled) 1f else .62f)
            .semantics { contentDescription = "查看构建产物"; role = Role.Button },
        color = LocalStudioVisuals.current.panel,
        contentColor = colors.onSurface,
        shape = shape,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().studioPressScale(interactions, enabled, pressedScale = .985f)
                .padding(horizontal = 13.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            StudioApkIcon(artifact)
            StudioApkLabel(artifact, Modifier.weight(1f), detail = if (current) "本次构建" else "工程最近构建")
            StudioMark(StudioSymbol.Chevron, Modifier.size(14.dp), colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun StudioApkLabel(artifact: ProjectApk, modifier: Modifier, detail: String? = null) {
    val context = LocalContext.current
    val size = remember(artifact, context) { Formatter.formatShortFileSize(context, artifact.file.length()) }
    Column(modifier) {
        Text(
            artifact.displayName,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        Text(listOfNotNull(detail, size).joinToString(" · "), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
