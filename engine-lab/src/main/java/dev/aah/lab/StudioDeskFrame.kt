package dev.aah.lab

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

internal enum class DeskTab(val title: String, val symbol: StudioSymbol) {
    SESSION("对话", StudioSymbol.Chat),
    FILES("文件", StudioSymbol.Files),
    BUILD("构建", StudioSymbol.Build),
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
    onReturn: () -> Unit,
    sessions: List<StudioTaskSummary>,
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
    onRestore: () -> Unit,
    content: @Composable (DeskTab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val name = projectName?.takeIf { it.isNotBlank() }
    Surface(Modifier.fillMaxSize(), color = colors.surface) {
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
                    sessions = sessions, selectedId = selectedId,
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
                    Box(Modifier.weight(1f).fillMaxHeight()) {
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
    taskTitle: String,
    activeTask: Boolean,
    sessions: List<StudioTaskSummary>,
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
    Column(modifier.background(colors.surfaceContainerLow)
        .padding(horizontal = 12.dp, vertical = if (compact) 4.dp else 10.dp)) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically) {
                DeskBrandMark(30.dp)
                Text("AAH Studio", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (dismiss != null) StudioIconButton(StudioSymbol.Close, "关闭导航", onClick = dismiss)
            }
            Spacer(Modifier.height(if (compact) 4.dp else 12.dp))
            DeskNewTask(canChangeProject, onNew)
            Spacer(Modifier.height(8.dp))
            DeskSidebarAction(StudioSymbol.FolderOpen, "打开工程", onOpen, enabled = canChangeProject)
            DeskSidebarAction(StudioSymbol.History, "任务", onTasks, active = panel == StudioPage.TASKS)
            DeskSidebarAction(StudioSymbol.Layers, "作品", onLibrary, active = panel == StudioPage.LIBRARY)
            DeskSidebarAction(StudioSymbol.Settings, "设置", onSettings)
            if (taskTitle.isNotBlank() || sessions.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = colors.outlineVariant)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("最近对话", Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    if (onHistory != null) {
                        StudioIconButton(StudioSymbol.History, "历史对话", enabled = canChangeProject, onClick = onHistory)
                    }
                }
                if (taskTitle.isNotBlank() && sessions.none { it.sessionId == selectedId }) {
                    DeskSessionItem(taskTitle, activeTask, onClick = onTask)
                }
                sessions.forEach { session ->
                    key(session.sessionId) {
                        val current = selectedId == session.sessionId
                        DeskSessionItem(session.task, activeTask && current, enabled = canChangeProject,
                            onClick = { if (current) onTask() else onSelect(session.sessionId) })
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
private fun DeskNewTask(enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val background by animateColorAsState(
        if (pressed) colors.onPrimaryContainer else colors.primary,
        tween(120),
        label = "new task background",
    )
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = Modifier.fillMaxWidth(),
        color = background,
        contentColor = if (enabled) colors.onPrimary else colors.onPrimary.copy(alpha = .6f),
        shape = RoundedCornerShape(14.dp),
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(horizontal = 13.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StudioMark(StudioSymbol.Edit, Modifier.size(19.dp))
            Text("新对话", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun DeskSessionItem(taskTitle: String, active: Boolean, onClick: () -> Unit, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val tint by animateColorAsState(
        if (active) colors.onPrimaryContainer else colors.onSurfaceVariant, tween(150), label = "session label",
    )
    val highlight by animateColorAsState(
        if (active) colors.primaryContainer else Color.Transparent, tween(150), label = "session selection",
    )
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium).background(highlight)
            .selectable(active, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StudioMark(StudioSymbol.Chat, Modifier.size(17.dp), tint)
        Text(taskTitle, color = tint, style = MaterialTheme.typography.bodyMedium, maxLines = 2,
            overflow = TextOverflow.Ellipsis, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
private fun DeskSidebarAction(
    symbol: StudioSymbol, title: String, onClick: () -> Unit, enabled: Boolean = true, active: Boolean? = null,
) {
    val colors = MaterialTheme.colorScheme
    val tint by animateColorAsState(when {
        !enabled -> colors.onSurface.copy(alpha = .38f)
        active == true -> colors.onPrimaryContainer
        else -> colors.onSurface
    }, tween(150), label = "sidebar text")
    val fill by animateColorAsState(if (active == true) colors.primaryContainer else Color.Transparent,
        tween(150), label = "sidebar selection")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium).background(fill)
            .then(if (active == null) Modifier.clickable(enabled, role = Role.Button, onClick = onClick)
                else Modifier.selectable(active, enabled = enabled, role = Role.Tab, onClick = onClick))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StudioMark(symbol, Modifier.size(20.dp), tint)
        Text(title, style = MaterialTheme.typography.labelLarge, color = tint)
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
                Modifier.widthIn(max = 1340.dp).fillMaxWidth()
                    .padding(start = if (onOpenSidebar == null) inset else 4.dp, end = inset),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onOpenSidebar != null) {
                    IconButton(onClick = onOpenSidebar) {
                        StudioMark(StudioSymbol.Menu, description = "打开导航")
                    }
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
    val tabWidth = 83.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.36f)
    val indicatorOffset by animateDpAsState(
        tabWidth * active.ordinal,
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 600f),
        label = "workspace tab indicator",
    )
    Box {
        Row(Modifier.selectableGroup()) {
            DeskTab.entries.forEach { tab ->
                val selected = tab == active
                val tint by animateColorAsState(
                    if (selected) colors.primary else colors.onSurfaceVariant, tween(150), label = "workspace tab label",
                )
                Row(
                    Modifier.width(tabWidth).heightIn(min = 52.dp).clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                        .selectable(selected, role = Role.Tab, onClick = { onTab(tab) })
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StudioMark(tab.symbol, Modifier.size(18.dp), tint)
                    Text(tab.title, style = MaterialTheme.typography.labelLarge, color = tint,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Box(
            Modifier.align(Alignment.BottomStart).offset(x = indicatorOffset + 10.dp)
                .width(tabWidth - 20.dp).height(3.dp)
                .background(colors.primary, RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)),
        )
    }
}
