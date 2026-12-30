package dev.aah.lab

import androidx.compose.ui.res.stringResource
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

internal enum class DeskTab(@androidx.annotation.StringRes val label: Int, val symbol: StudioSymbol) {
    SESSION(R.string.studio_home_chat, StudioSymbol.Chat),
    FILES(R.string.studio_home_files, StudioSymbol.Files),
    BUILD(R.string.studio_home_build, StudioSymbol.Build),
}

@Composable
internal fun StudioDeskFrame(
    projectName: String?,
    taskTitle: String,
    target: String,
    targets: List<StudioProjectAction>,
    panel: Pair<StudioPage, String>?,
    overlays: @Composable (Pair<StudioPage, String>) -> Unit,
    onHistory: (() -> Unit)?,
    onFind: (() -> Unit)?,
    onReturn: () -> Unit,
    sessions: List<StudioTaskSummary>,
    hasDraft: (String?) -> Boolean,
    selectedId: String?,
    onSelect: (String) -> Unit,
    tab: DeskTab,
    onTab: (DeskTab) -> Unit,
    onNew: () -> Unit,
    onOpen: () -> Unit,
    onSettings: () -> Unit,
    onTasks: () -> Unit,
    onLibrary: () -> Unit,
    canChangeProject: Boolean,
    drafting: Boolean,
    onWorkspaceSize: (IntSize) -> Unit,
    onRestore: () -> Unit,
    content: @Composable (DeskTab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val name = projectName?.takeIf { it.isNotBlank() }
    // Both backdrops are already drawn behind the entire workspace.
    val showBackdrop = LocalStudioVisuals.current.mode == StudioThemeMode.MIST ||
        LocalStudioSystemWallpaperVisible.current
    Surface(Modifier.fillMaxSize(), color = if (showBackdrop) Color.Transparent else colors.surface,
        contentColor = colors.onSurface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val compact = maxHeight < 420.dp
            val showHeader = tab != DeskTab.SESSION || maxHeight >= 260.dp ||
                WindowInsets.ime.getBottom(LocalDensity.current) == 0
            val permanentSidebar = maxWidth >= 820.dp
            val sidebarWidth = if (maxWidth < 940.dp) 196.dp else 232.dp
            val inset = if (maxWidth < 940.dp) 16.dp else 24.dp
            // The permanent rail has no drawer anchors. Do not carry its zero offset into a narrow window.
            val drawer = key(permanentSidebar) { rememberDrawerState(DrawerValue.Closed) }
            val scope = rememberCoroutineScope()
            fun closeDrawer() {
                if (!permanentSidebar) scope.launch { drawer.close() }
            }
            val sidebar: @Composable (Modifier) -> Unit = { modifier ->
                DeskSidebar(
                    panel = panel?.first,
                    dismiss = if (permanentSidebar) null else ::closeDrawer,
                    onHistory = onHistory?.let { history -> { closeDrawer(); history() } },
                    onFind = onFind?.let { find -> { closeDrawer(); find() } },
                    sessions = sessions, hasDraft = hasDraft, selectedId = selectedId,
                    onSelect = { closeDrawer(); onSelect(it) },
                    taskTitle = taskTitle,
                    activeTask = !drafting && tab == DeskTab.SESSION && panel == null,
                    onTask = {
                        closeDrawer()
                        onReturn()
                        if (drafting) onRestore() else onTab(DeskTab.SESSION)
                    },
                    onNew = { closeDrawer(); onNew() },
                    onOpen = { closeDrawer(); onOpen() },
                    onSettings = { closeDrawer(); onSettings() },
                    onTasks = { closeDrawer(); onTasks() },
                    onLibrary = { closeDrawer(); onLibrary() },
                    canChangeProject = canChangeProject,
                    compact = compact,
                    modifier = modifier.fillMaxHeight(),
                )
            }
            ModalNavigationDrawer(
                drawerState = drawer,
                gesturesEnabled = !permanentSidebar,
                drawerContent = {
                    if (!permanentSidebar) {
                        ModalDrawerSheet(drawer, modifier = Modifier.width(256.dp),
                            drawerContainerColor = colors.surfaceContainerLow) {
                            sidebar(Modifier.fillMaxWidth())
                        }
                    }
                },
            ) {
                Row(Modifier.fillMaxSize()) {
                    if (permanentSidebar) {
                        sidebar(Modifier.width(sidebarWidth))
                        Spacer(Modifier.width(1.dp).fillMaxHeight().background(colors.outlineVariant))
                    }
                    Box(Modifier.weight(1f).fillMaxHeight().onSizeChanged(onWorkspaceSize)) {
                        StudioPhotoBackground(LocalStudioPhoto.current)
                        StudioWorkspaceLayer(panel, overlays, active = permanentSidebar || drawer.isClosed) {
                            DeskMainPane(
                                name, target, targets, canChangeProject, tab, onTab, inset, compact,
                                showHeader = showHeader,
                                onOpenSidebar = if (permanentSidebar) null else { { scope.launch { drawer.open() } } },
                                modifier = Modifier.fillMaxSize(),
                                content = content,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeskSidebar(
    panel: StudioPage?,
    dismiss: (() -> Unit)?,
    onHistory: (() -> Unit)?,
    onFind: (() -> Unit)?,
    taskTitle: String,
    activeTask: Boolean,
    sessions: List<StudioTaskSummary>,
    hasDraft: (String?) -> Boolean,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onTask: () -> Unit,
    onNew: () -> Unit,
    onOpen: () -> Unit,
    onSettings: () -> Unit,
    onTasks: () -> Unit,
    onLibrary: () -> Unit,
    canChangeProject: Boolean,
    compact: Boolean,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.background(LocalStudioVisuals.current.sidebar)
        .padding(horizontal = 12.dp, vertical = if (compact) 4.dp else 10.dp)) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically) {
                DeskBrandMark(30.dp)
                Text("AAH Studio", Modifier.weight(1f).wrapContentWidth(Alignment.Start).studioInkTitle(),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (dismiss != null) StudioIconButton(StudioSymbol.Close, stringResource(R.string.studio_home_close_nav), onClick = dismiss)
            }
            Spacer(Modifier.height(if (compact) 4.dp else 12.dp))
            DeskNewTask(canChangeProject, hasDraft(null), onNew)
            Spacer(Modifier.height(8.dp))
            DeskSidebarAction(StudioSymbol.FolderOpen, stringResource(R.string.studio_home_open_project), onOpen, enabled = canChangeProject)
            Column(Modifier.selectableGroup()) {
                DeskSidebarAction(StudioSymbol.History, stringResource(R.string.studio_home_tasks), onTasks, active = panel == StudioPage.TASKS)
                DeskSidebarAction(StudioSymbol.Layers, stringResource(R.string.studio_home_library), onLibrary, active = panel == StudioPage.LIBRARY)
            }
            DeskSidebarAction(StudioSymbol.Settings, stringResource(R.string.studio_settings_title), onSettings)
            if (onHistory != null || taskTitle.isNotBlank() || sessions.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = colors.outlineVariant)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.studio_home_recent_chats), Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    if (onFind != null) StudioIconButton(StudioSymbol.Search, stringResource(R.string.studio_home_search_chat), onClick = onFind)
                    if (onHistory != null) {
                        StudioIconButton(StudioSymbol.History, stringResource(R.string.studio_chat_history), enabled = canChangeProject, onClick = onHistory)
                    }
                }
                Column(Modifier.selectableGroup()) {
                    if (taskTitle.isNotBlank() && sessions.none { it.sessionId == selectedId }) {
                        DeskSessionItem(taskTitle, activeTask, onClick = onTask,
                            draft = selectedId != null && hasDraft(selectedId))
                    }
                    rememberConversationGroups(sessions).forEach { (group, rows) ->
                        Text(stringResource(group.label), Modifier.padding(start = 10.dp, top = 10.dp, bottom = 4.dp),
                            style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                        rows.forEach { session ->
                            key(session.sessionId) {
                                val current = selectedId == session.sessionId
                                DeskSessionItem(session.task, activeTask && current, enabled = canChangeProject,
                                    draft = hasDraft(session.sessionId),
                                    pinned = session.pinned, onClick = { if (current) onTask() else onSelect(session.sessionId) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DeskBrandMark(size: Dp, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val foreground = colors.onPrimary
    Canvas(modifier.size(size).background(colors.primary, RoundedCornerShape(size * 0.26f))) {
        val unit = this.size.minDimension / 28f
        drawPath(Path().apply {
            moveTo(6f * unit, 20f * unit)
            lineTo(12.6f * unit, 7.9f * unit)
            lineTo(17f * unit, 7.9f * unit)
            lineTo(10.4f * unit, 20f * unit)
            close()
            moveTo(13.1f * unit, 20f * unit)
            lineTo(18.1f * unit, 10.8f * unit)
            lineTo(23.4f * unit, 20f * unit)
            lineTo(19.4f * unit, 20f * unit)
            lineTo(18.1f * unit, 17.8f * unit)
            lineTo(16.9f * unit, 20f * unit)
            close()
        }, foreground)
    }
}

@Composable
private fun DeskNewTask(enabled: Boolean, draft: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    // The workbench's new-conversation shortcut shares the current-thread treatment.
    // Only native AAH and the ink notebook use a solid primary button here.
    val solid = visual.mode == StudioThemeMode.NATIVE || visual.mode == StudioThemeMode.SKETCHBOOK
    val ink = if (solid) visual.onAction else visual.onSelection
    val rim = if (solid) visual.actionBorder else visual.selectionBorder
    val shape = when (visual.mode) {
        StudioThemeMode.NATIVE -> RoundedCornerShape(14.dp)
        StudioThemeMode.SKETCHBOOK -> MaterialTheme.shapes.large
        else -> studioSelectionShape()
    }
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val background by animateColorAsState(
        when {
            !enabled -> colors.onSurface.copy(alpha = .12f)
            solid && pressed -> visual.actionPressed
            solid -> visual.action
            pressed -> colors.surfaceContainerHigh
            else -> visual.selection
        },
        tween(120),
        label = "new task background",
    )
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = Modifier.fillMaxWidth().then(if (enabled) Modifier.studioInkFrame(shape) else Modifier)
            .studioFocusRing(interactionSource, shape, enabled, ink),
        color = background,
        contentColor = if (enabled) ink else colors.onSurface.copy(alpha = .38f),
        border = if (enabled && rim.alpha > 0f) BorderStroke(1.dp, rim) else null,
        shape = shape,
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).studioPressScale(interactionSource, enabled, pressedScale = .97f)
                .padding(horizontal = 13.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StudioMark(StudioSymbol.Edit, Modifier.size(19.dp))
            Text(if (draft) stringResource(R.string.studio_home_resume_new_draft) else stringResource(R.string.studio_home_new_chat), style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun DeskSessionItem(taskTitle: String, active: Boolean, onClick: () -> Unit, enabled: Boolean = true,
    draft: Boolean, pinned: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val shape = studioSelectionShape()
    val tint by animateColorAsState(when {
        !enabled -> colors.onSurface.copy(alpha = .38f)
        active -> visual.onSelection
        else -> colors.onSurfaceVariant
    }, tween(150), label = "session label")
    val highlight by animateColorAsState(when {
        !active -> Color.Transparent
        !enabled -> colors.onSurface.copy(alpha = .12f)
        else -> visual.selection
    }, tween(150), label = "session selection")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).background(highlight, shape)
            .studioSelectionEdge(active && enabled, shape)
            .studioControl(shape, selected = active, enabled = enabled,
                role = Role.Tab, pressedScale = .98f, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StudioMark(if (pinned) StudioSymbol.Pinned else StudioSymbol.Chat, Modifier.size(17.dp), tint)
        if (draft) StudioDraftBadge(active)
        Text(taskTitle, color = tint, style = MaterialTheme.typography.bodyMedium, maxLines = 2,
            overflow = TextOverflow.Ellipsis, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
private fun DeskSidebarAction(
    symbol: StudioSymbol, title: String, onClick: () -> Unit, enabled: Boolean = true, active: Boolean? = null,
) {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val shape = studioSelectionShape()
    val tint by animateColorAsState(when {
        !enabled -> colors.onSurface.copy(alpha = .38f)
        active == true -> visual.onSelection
        else -> colors.onSurface
    }, tween(150), label = "sidebar text")
    val fill by animateColorAsState(if (active == true) visual.selection else Color.Transparent,
        tween(150), label = "sidebar selection")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).background(fill, shape)
            .studioSelectionEdge(active == true, shape)
            .studioControl(shape, selected = active, enabled = enabled,
                role = if (active == null) Role.Button else Role.Tab, pressedScale = .98f, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StudioMark(symbol, Modifier.size(20.dp), tint)
        Text(title, style = MaterialTheme.typography.labelLarge, color = tint,
            fontWeight = if (active == true) FontWeight.SemiBold else FontWeight.Medium)
    }
}

@Composable
private fun DeskMainPane(
    projectName: String?,
    target: String,
    targets: List<StudioProjectAction>,
    enabled: Boolean,
    tab: DeskTab,
    onTab: (DeskTab) -> Unit,
    inset: Dp,
    compact: Boolean,
    showHeader: Boolean,
    onOpenSidebar: (() -> Unit)?,
    modifier: Modifier,
    content: @Composable (DeskTab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val tabState = rememberSaveableStateHolder()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (showHeader) {
            Row(
                Modifier.widthIn(max = 1340.dp).fillMaxWidth().studioPhotoBacking()
                    .padding(start = if (onOpenSidebar == null) inset else 4.dp, end = inset),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onOpenSidebar != null) {
                    StudioIconButton(StudioSymbol.Menu, stringResource(R.string.studio_open_navigation), onClick = onOpenSidebar)
                }
                if (tab == DeskTab.SESSION) {
                    StudioTarget(target, targets, enabled, Modifier.weight(1f))
                } else {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        if (projectName != null) {
                            StudioMark(StudioSymbol.Folder, Modifier.size(19.dp), colors.primary)
                            Text(projectName, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis)
                        }
                    }
                }
                DeskTabs(tab) { next ->
                    focus.clearFocus()
                    keyboard?.hide()
                    onTab(next)
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
        }
        StudioSwitch(tab, "workspace pane",
            Modifier.widthIn(max = 1340.dp).fillMaxWidth().weight(1f).padding(horizontal = inset),
            order = { it.ordinal }) { displayedTab ->
            Column(Modifier.fillMaxSize()) {
                Spacer(Modifier.height(if (compact) 4.dp else 12.dp))
                Box(Modifier.fillMaxWidth().weight(1f), propagateMinConstraints = true) {
                    tabState.SaveableStateProvider(displayedTab.name) { content(displayedTab) }
                }
            }
        }
    }
}

@Composable
private fun DeskTabs(active: DeskTab, onTab: (DeskTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)
    StudioSelectionStrip(DeskTab.entries.size, active.ordinal, recoil = 1.25.dp, indicator = { rect ->
        val inset = 10.dp.toPx()
        val height = 3.dp.toPx()
        drawRoundRect(colors.primary, Offset(rect.left + inset, rect.bottom - height),
            Size(rect.width - 2 * inset, height), CornerRadius(height))
    }) { index, placement ->
        val tab = DeskTab.entries[index]
        val selected = tab == active
        val tint by animateColorAsState(
            if (selected) colors.primary else colors.onSurfaceVariant, tween(150), label = "workspace tab label",
        )
        Row(
            placement.widthIn(min = 83.dp).heightIn(min = 52.dp)
                .studioControl(shape, selected = selected, role = Role.Tab) { onTab(tab) }
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StudioMark(tab.symbol, Modifier.size(18.dp), tint)
            Text(stringResource(tab.label), style = MaterialTheme.typography.labelLarge, color = tint,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
        }
    }
}
