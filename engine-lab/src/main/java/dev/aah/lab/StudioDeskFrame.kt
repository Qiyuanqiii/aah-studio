package dev.aah.lab

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.withSaveLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import kotlinx.coroutines.launch

internal enum class DeskTab(@androidx.annotation.StringRes val label: Int, val symbol: StudioSymbol) {
    SESSION(R.string.studio_home_chat, StudioSymbol.Chat),
    FILES(R.string.studio_home_files, StudioSymbol.Files),
    BUILD(R.string.studio_home_build, StudioSymbol.Build),
}

private val DockWidth = 60.dp
private val DockHeight = 320.dp
private val DeskGap = 10.dp

/** Keep the desk usable in a split window. A 1080 dp tablet still fits a 750 dp preview. */
internal data class StudioDeskLayout(val width: Dp, val height: Dp) {
    val compact = height < 420.dp
    val horizontalMargin = if (width < 700.dp) 8.dp else 12.dp
    val verticalMargin = if (compact) 4.dp else 12.dp
    val dock = width >= 700.dp && height >= DockHeight + verticalMargin * 2
    val sidebarWidth = when {
        !dock || width < 900.dp -> 0.dp
        width < 1140.dp -> 192.dp
        else -> 224.dp
    }
    val dockSpace = if (dock) DockWidth + DeskGap else 0.dp
    val inset = when {
        width < 1000.dp -> 12.dp
        width < 1140.dp -> 16.dp
        else -> 20.dp
    }

    fun reservedWidth(expanded: Boolean) =
        if (expanded && sidebarWidth > 0.dp) dockSpace + sidebarWidth + DeskGap else dockSpace

    // Match the independent pixel rounding used by padding() and size().
    fun travel(viewport: Constraints, density: Density): IntSize = with(density) {
        IntSize(
            (viewport.maxWidth - horizontalMargin.roundToPx() * 2 - DockWidth.roundToPx()).coerceAtLeast(0),
            (viewport.maxHeight - verticalMargin.roundToPx() * 2 - DockHeight.roundToPx()).coerceAtLeast(0),
        )
    }
}

/** Logical start/end plus a fraction of the unobscured travel, never stale screen pixels. */
internal data class StudioDockAnchor(val atEnd: Boolean = false, val fraction: Float = .5f) {
    fun offset(travel: IntSize) = Offset(if (atEnd) travel.width.toFloat() else 0f, travel.height * fraction)

    fun settle(point: Offset, travel: IntSize) = StudioDockAnchor(
        if (travel.width == 0) atEnd else point.x >= travel.width / 2f,
        if (travel.height == 0) fraction else (point.y / travel.height).coerceIn(0f, 1f),
    )
}

/** Preserve the user's placement when the phone layout temporarily replaces the desk. */
@Stable
internal class StudioDeskPlacement(anchor: StudioDockAnchor = StudioDockAnchor(), sidebar: Boolean? = null) {
    var dock by mutableStateOf(anchor)
    var expanded by mutableStateOf(sidebar)

    companion object {
        val Saver = listSaver<StudioDeskPlacement, Any?>(
            save = { listOf(it.dock.atEnd, it.dock.fraction, it.expanded) },
            restore = { StudioDeskPlacement(StudioDockAnchor(it[0] as Boolean, it[1] as Float), it[2] as Boolean?) },
        )
    }
}

internal fun studioDockDrag(point: Offset, delta: Offset, travel: IntSize, rtl: Boolean) = Offset(
    (point.x + if (rtl) -delta.x else delta.x).coerceIn(0f, travel.width.toFloat()),
    (point.y + delta.y).coerceIn(0f, travel.height.toFloat()),
)

@Composable
internal fun StudioDeskFrame(
    placement: StudioDeskPlacement,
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
    onCreate: () -> Unit,
    onOpen: () -> Unit,
    onSettings: () -> Unit,
    onTasks: () -> Unit,
    onLibrary: () -> Unit,
    canChangeProject: Boolean,
    drafting: Boolean,
    onWorkspaceSize: (IntSize) -> Unit,
    onRestore: () -> Unit,
    allowFold: Boolean,
    content: @Composable (DeskTab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val name = projectName?.takeIf { it.isNotBlank() }
    val dock = placement.dock
    Surface(Modifier.fillMaxSize(), color = Color.Transparent, contentColor = colors.onSurface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val layout = StudioDeskLayout(maxWidth, maxHeight)
            val density = LocalDensity.current
            val viewport = constraints
            val showHeader = tab != DeskTab.SESSION || maxHeight >= 260.dp ||
                WindowInsets.ime.getBottom(density) == 0
            val permanentSidebar = layout.sidebarWidth > 0.dp
            // A fresh workspace has no recent list. Once toggled, keep the user's choice.
            val showSidebar = permanentSidebar && (placement.expanded ?: (taskTitle.isNotBlank() || sessions.isNotEmpty()))
            // The permanent rail has no drawer anchors. Do not carry its zero offset into a narrow window.
            val drawer = key(permanentSidebar) { rememberDrawerState(DrawerValue.Closed) }
            val scope = rememberCoroutineScope()
            val canFold = layout.dock && panel == null && allowFold && drawer.isClosed
            // Folding is transient. A narrower window, approval or external navigation restores the desk.
            var folded by remember(canFold, tab, selectedId) { mutableStateOf(false) }
            fun openDrawer() { scope.launch { drawer.open() } }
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
                    onCreate = { closeDrawer(); onCreate() },
                    onOpen = { closeDrawer(); onOpen() },
                    onSettings = { closeDrawer(); onSettings() },
                    onTasks = { closeDrawer(); onTasks() },
                    onLibrary = { closeDrawer(); onLibrary() },
                    canChangeProject = canChangeProject,
                    compact = layout.compact,
                    modifier = if (permanentSidebar) modifier else modifier.fillMaxHeight(),
                )
            }
            ModalNavigationDrawer(
                drawerState = drawer,
                gesturesEnabled = !permanentSidebar,
                drawerContent = {
                    if (!permanentSidebar) {
                        // The drawer overlaps text. Give its glass a solid base.
                        ModalDrawerSheet(drawer, modifier = Modifier.padding(10.dp).width(276.dp),
                            drawerShape = StudioGlassRole.Sidebar.shape, drawerContainerColor = colors.surface) {
                            sidebar(Modifier.fillMaxWidth())
                        }
                    }
                },
            ) {
                Box(Modifier.fillMaxSize().padding(layout.horizontalMargin, layout.verticalMargin)) {
                    if (permanentSidebar) {
                        val open = showSidebar && !folded
                        val right = dock.atEnd xor (LocalLayoutDirection.current == LayoutDirection.Rtl)
                        val pivot = TransformOrigin(if (right) 1f else 0f, dock.fraction)
                        AnimatedVisibility(
                            visible = open,
                            modifier = Modifier.align(if (dock.atEnd) Alignment.CenterEnd else Alignment.CenterStart)
                                .deskEdgePadding(dock.atEnd, layout.dockSpace).studioActive(open),
                            enter = fadeIn(tween(155)) + scaleIn(tween(220, easing = StudioEase), .91f, pivot),
                            exit = fadeOut(tween(115)) + scaleOut(tween(135), .94f, pivot),
                        ) {
                            sidebar(Modifier.width(layout.sidebarWidth))
                        }
                    }
                    DeskWindow(
                        dock, layout.reservedWidth(showSidebar), folded,
                        onWorkspaceSize = onWorkspaceSize, restore = { folded = false },
                    ) {
                        StudioWorkspaceLayer(panel, overlays, active = !folded && (permanentSidebar || drawer.isClosed)) {
                            DeskMainPane(
                                name, target, targets, canChangeProject, tab, onTab, layout.inset, layout.compact,
                                showHeader = showHeader, showBrand = layout.dock && !showSidebar,
                                onOpenSidebar = if (layout.dock) null else ::openDrawer,
                                onFold = if (canFold) ({ folded = true }) else null,
                                modifier = Modifier.fillMaxSize(),
                                content = content,
                            )
                        }
                    }
                    if (layout.dock) {
                        DeskDock(
                            dock, layout.travel(viewport, density), onMove = { placement.dock = it }, expanded = showSidebar && !folded,
                            onToggle = {
                                if (permanentSidebar) placement.expanded = folded || !showSidebar else openDrawer()
                                folded = false
                            },
                            panel = panel?.first, draft = hasDraft(null), enabled = canChangeProject,
                            onNew = { folded = false; onNew() },
                            onTasks = { folded = false; onTasks() },
                            onLibrary = { folded = false; onLibrary() },
                            onSettings = { folded = false; onSettings() },
                            modifier = Modifier.studioActive(permanentSidebar || drawer.isClosed),
                        )
                    }
                }
            }
        }
    }
}

private fun Modifier.deskEdgePadding(end: Boolean, space: Dp) =
    if (end) padding(end = space) else padding(start = space)

@Composable
private fun DeskWindow(
    dock: StudioDockAnchor, reserved: Dp, folded: Boolean,
    onWorkspaceSize: (IntSize) -> Unit, restore: () -> Unit, content: @Composable () -> Unit,
) {
    val progress = animateFloatAsState(if (folded) 0f else 1f,
        spring(dampingRatio = .88f, stiffness = 520f), label = "desk fold")
    val right = dock.atEnd xor (LocalLayoutDirection.current == LayoutDirection.Rtl)
    // Expand the single backdrop behind the dock. Keep the editor's width and its composition stable.
    val spare = if (folded) reserved else 0.dp
    val solidMist = LocalStudioVisuals.current.mistBackdropTint.alpha == 1f
    Box(Modifier.deskEdgePadding(dock.atEnd, reserved - spare).fillMaxSize()
        .studioGlass(StudioGlassRole.Window, elevated = !solidMist)) {
        StudioSceneContent {
            Box(
                Modifier.deskEdgePadding(dock.atEnd, spare).fillMaxSize().onSizeChanged(onWorkspaceSize)
                    .studioActive(!folded).graphicsLayer {
                        val open = progress.value.coerceIn(0f, 1f)
                        val y = (size.height - DockHeight.toPx()) * dock.fraction + 30.dp.toPx()
                        transformOrigin = TransformOrigin(if (right) 1f else 0f, (y / size.height.coerceAtLeast(1f)).coerceIn(0f, 1f))
                        scaleX = .08f + .92f * open
                        scaleY = scaleX
                        alpha = open
                    },
            ) { content() }
            if (folded) {
                Row(
                    Modifier.align(Alignment.Center).padding(horizontal = DockWidth + DeskGap)
                        .studioGlass(StudioGlassRole.Toolbar)
                        .studioControl(StudioGlassRole.Toolbar.shape, onClick = restore)
                        .heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DeskBrandMark(30.dp)
                    Text(stringResource(R.string.studio_dock_restore), style = MaterialTheme.typography.titleMedium)
                    StudioMark(StudioSymbol.Fullscreen, Modifier.size(20.dp))
                }
            }
        }
    }
    BackHandler(enabled = folded, onBack = restore)
}

private enum class DeskDockSlot { NEW, NAVIGATION, GRIP, TASKS, LIBRARY, SETTINGS }

@Composable
private fun DeskDock(
    anchor: StudioDockAnchor, travel: IntSize, onMove: (StudioDockAnchor) -> Unit,
    expanded: Boolean, onToggle: () -> Unit, panel: StudioPage?, draft: Boolean,
    enabled: Boolean, onNew: () -> Unit, onTasks: () -> Unit, onLibrary: () -> Unit,
    onSettings: () -> Unit, modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val step = with(LocalDensity.current) { 32.dp.toPx() }
    var drag by remember(travel, rtl) { mutableStateOf<Offset?>(null) }
    val position = key(travel, rtl) {
        animateOffsetAsState(
            drag ?: anchor.offset(travel), if (drag == null) tween(160, easing = StudioEase) else snap(),
            label = "dock position",
        )
    }
    val selected = when (panel) {
        StudioPage.TASKS -> DeskDockSlot.TASKS
        StudioPage.LIBRARY -> DeskDockSlot.LIBRARY
        else -> if (expanded || !enabled) DeskDockSlot.NAVIGATION else DeskDockSlot.NEW
    }
    val reset = stringResource(R.string.studio_dock_reset)
    val grip = stringResource(R.string.studio_dock_move)
    Column(
        Modifier.offset { position.value.round() }.size(DockWidth, DockHeight).then(modifier)
            .pointerInput(travel, rtl, anchor) {
                // Only claim a drag after touch slop. Ordinary taps belong to the real buttons.
                detectDragGestures(
                    onDragStart = { drag = position.value },
                    onDragCancel = { drag = null },
                    onDragEnd = {
                        drag?.let { onMove(anchor.settle(it, travel)) }
                        drag = null
                    },
                ) { change, delta ->
                    change.consume()
                    drag = studioDockDrag(drag ?: position.value, delta, travel, rtl)
                }
            }
            .studioGlass(StudioGlassRole.Dock).padding(horizontal = 5.dp, vertical = 6.dp)
            .dockCursor(selected, colors.onSurface, colors.surface),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        DeskDockKey(StudioSymbol.Edit, stringResource(if (draft) R.string.studio_home_resume_new_draft
            else R.string.studio_home_new_chat), anchor.atEnd, selected == DeskDockSlot.NEW, onNew, enabled = enabled)
        DeskDockKey(StudioSymbol.Menu, stringResource(if (expanded) R.string.studio_home_close_nav
            else R.string.studio_open_navigation), anchor.atEnd, selected == DeskDockSlot.NAVIGATION, onToggle)
        DeskDockHint(grip, anchor.atEnd) {
            Box(
                Modifier.size(48.dp).semantics {
                    contentDescription = grip
                    customActions = listOf(CustomAccessibilityAction(reset) { onMove(StudioDockAnchor()); true })
                }.onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || drag != null ||
                        event.isAltPressed || event.isCtrlPressed || event.isMetaPressed) return@onPreviewKeyEvent false
                    val next = when (event.key) {
                        Key.DirectionLeft -> anchor.copy(atEnd = rtl)
                        Key.DirectionRight -> anchor.copy(atEnd = !rtl)
                        Key.DirectionUp, Key.DirectionDown -> anchor.settle(anchor.offset(travel) +
                            Offset(0f, if (event.key == Key.DirectionUp) -step else step), travel)
                        Key.MoveHome -> StudioDockAnchor()
                        else -> return@onPreviewKeyEvent false
                    }
                    // Let directional focus leave the grip when it reaches the edge.
                    if (next == anchor) return@onPreviewKeyEvent false
                    onMove(next)
                    true
                }.studioControl(RoundedCornerShape(15.dp)) { onMove(anchor.copy(atEnd = !anchor.atEnd)) },
                contentAlignment = Alignment.Center,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    for (width in listOf(24.dp, 16.dp)) {
                        Spacer(Modifier.size(width, 2.dp).background(colors.onSurfaceVariant, RoundedCornerShape(1.dp)))
                    }
                }
            }
        }
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            DeskDockKey(StudioSymbol.History, stringResource(R.string.studio_home_tasks), anchor.atEnd,
                selected == DeskDockSlot.TASKS, onTasks, tab = true)
            DeskDockKey(StudioSymbol.Layers, stringResource(R.string.studio_home_library), anchor.atEnd,
                selected == DeskDockSlot.LIBRARY, onLibrary, tab = true)
        }
        DeskDockKey(StudioSymbol.Settings, stringResource(R.string.studio_settings_title), anchor.atEnd,
            false, onSettings)
    }
}

/** Recolor the portion of each glyph inside the moving cursor, without duplicating controls. */
@Composable
private fun Modifier.dockCursor(selected: DeskDockSlot, fill: Color, ink: Color): Modifier {
    val target = selected.ordinal.toFloat()
    val slot = animateFloatAsState(target, tween(240, easing = StudioEase), label = "dock cursor")
    return drawWithCache {
        val side = 44.dp.toPx()
        val plate = Size(side, side)
        val radius = CornerRadius(15.dp.toPx())
        val gap = (size.width - side) / 2
        val top = (48.dp.toPx() - side) / 2
        val pitch = (size.height - 48.dp.toPx()) / (DeskDockSlot.entries.size - 1)
        val paint = Paint()
        val bounds = Rect(Offset.Zero, size)
        onDrawWithContent {
            val origin = Offset(gap, top + slot.value * pitch)
            drawRoundRect(fill, origin, plate, radius)
            if (slot.value == target) drawContent()
            else drawContext.canvas.withSaveLayer(bounds, paint) {
                drawContent()
                drawRect(fill, blendMode = BlendMode.SrcAtop)
                drawRoundRect(ink, origin, plate, radius, blendMode = BlendMode.SrcAtop)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeskDockHint(label: String, atEnd: Boolean? = null, content: @Composable () -> Unit) {
    val side = when (atEnd) {
        null -> TooltipAnchorPosition.Below
        true -> TooltipAnchorPosition.Start
        false -> TooltipAnchorPosition.End
    }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(side),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(),
        content = content,
    )
}

@Composable
private fun DeskDockKey(
    symbol: StudioSymbol, label: String, atEnd: Boolean, active: Boolean,
    onClick: () -> Unit, enabled: Boolean = true, tab: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val ink = when {
        !enabled -> colors.onSurface.copy(alpha = .38f)
        active -> colors.surface
        else -> colors.onSurface
    }
    DeskDockHint(label, atEnd) {
        Box(
            Modifier.size(48.dp).semantics { contentDescription = label }
                .studioControl(RoundedCornerShape(15.dp), selected = if (tab) active else null,
                    enabled = enabled, role = if (tab) Role.Tab else Role.Button,
                    pressedScale = .92f, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { StudioMark(symbol, Modifier.size(21.dp), ink) }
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
    onCreate: () -> Unit,
    onOpen: () -> Unit,
    onSettings: () -> Unit,
    onTasks: () -> Unit,
    onLibrary: () -> Unit,
    canChangeProject: Boolean,
    compact: Boolean,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.studioGlass(StudioGlassRole.Sidebar, elevated = dismiss == null)
        .padding(horizontal = 12.dp, vertical = if (compact) 4.dp else 10.dp)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically) {
                DeskBrandMark(30.dp)
                Text("AAH Studio", Modifier.weight(1f).wrapContentWidth(Alignment.Start).studioInkTitle(),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (dismiss != null) StudioIconButton(StudioSymbol.Close, stringResource(R.string.studio_home_close_nav), onClick = dismiss)
            }
            // Only a modal drawer hides the dock. A pinned panel owns just project and history.
            if (dismiss != null) {
                Spacer(Modifier.height(if (compact) 4.dp else 12.dp))
                DeskNewTask(canChangeProject, hasDraft(null), onNew)
                Spacer(Modifier.height(8.dp))
            }
            DeskSidebarAction(StudioSymbol.Plus, stringResource(R.string.studio_home_new_project), onCreate, enabled = canChangeProject)
            DeskSidebarAction(StudioSymbol.FolderOpen, stringResource(R.string.studio_home_open_project), onOpen, enabled = canChangeProject)
            if (dismiss != null) {
                Column(Modifier.selectableGroup()) {
                    DeskSidebarAction(StudioSymbol.History, stringResource(R.string.studio_home_tasks), onTasks, active = panel == StudioPage.TASKS)
                    DeskSidebarAction(StudioSymbol.Layers, stringResource(R.string.studio_home_library), onLibrary, active = panel == StudioPage.LIBRARY)
                }
                DeskSidebarAction(StudioSymbol.Settings, stringResource(R.string.studio_settings_title), onSettings)
            }
            if (dismiss == null || onHistory != null || taskTitle.isNotBlank() || sessions.isNotEmpty()) {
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
                if (sessions.isEmpty() && taskTitle.isBlank()) {
                    Text(stringResource(R.string.studio_home_no_recent_chats),
                        Modifier.padding(start = 10.dp, end = 10.dp, bottom = 12.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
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
    showBrand: Boolean,
    onOpenSidebar: (() -> Unit)?,
    onFold: (() -> Unit)?,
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
                    .padding(start = if (onOpenSidebar == null) inset else 6.dp, end = inset,
                        top = if (compact) 4.dp else 10.dp, bottom = if (compact) 0.dp else 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onOpenSidebar != null) {
                    StudioIconButton(StudioSymbol.Menu, stringResource(R.string.studio_open_navigation), onClick = onOpenSidebar)
                } else if (showBrand) {
                    DeskBrandMark(30.dp)
                    Spacer(Modifier.width(1.dp).height(18.dp).background(colors.outline))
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
                        } else {
                            Text("AAH Studio", style = MaterialTheme.typography.titleMedium, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                DeskTabs(tab) { next ->
                    focus.clearFocus()
                    keyboard?.hide()
                    onTab(next)
                }
                if (onFold != null) {
                    val foldLabel = stringResource(R.string.studio_dock_fold)
                    DeskDockHint(foldLabel) {
                        StudioIconButton(StudioSymbol.Down, foldLabel, onClick = {
                            focus.clearFocus()
                            keyboard?.hide()
                            onFold()
                        })
                    }
                }
            }
        }
        StudioSwitch(tab, "workspace pane",
            Modifier.widthIn(max = 1340.dp).fillMaxWidth().weight(1f).padding(horizontal = inset),
            order = { it.ordinal }) { displayedTab ->
            Column(Modifier.fillMaxSize()) {
                Spacer(Modifier.height(if (compact) 4.dp else 8.dp))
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
    val visual = LocalStudioVisuals.current
    val frame = remember { StudioSelectionFrame() }
    val shape = RoundedCornerShape(14.dp)
    StudioSelectionStrip(
        DeskTab.entries.size, active.ordinal,
        modifier = Modifier.widthIn(max = 320.dp)
            .studioGlass(StudioGlassRole.Toolbar, shape = RoundedCornerShape(18.dp), elevated = false)
            .padding(horizontal = 5.dp),
        spacing = 2.dp, recoil = 1.5.dp, frame = frame,
        indicator = { rect ->
            val line = 1.dp.toPx()
            val bounds = studioChoiceFillBounds(rect, line)
            val radius = CornerRadius(14.dp.toPx())
            drawRoundRect(visual.segment, bounds.topLeft, bounds.size, radius)
            if (visual.segmentBorder.alpha > 0f) {
                drawRoundRect(visual.segmentBorder, bounds.topLeft, bounds.size, radius, style = Stroke(line))
            }
        },
    ) { index, placement ->
        val tab = DeskTab.entries[index]
        val selected = tab == active
        val tint = if (selected) visual.onSegment else colors.onSurfaceVariant
        Row(
            placement.widthIn(min = 82.dp).heightIn(min = 48.dp)
                .studioControl(shape, selected = selected, role = Role.Tab) { onTab(tab) }
                .studioChoiceMotionInk(frame, shape, selected, visual.onSegment, colors.onSurfaceVariant)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StudioMark(tab.symbol, Modifier.size(18.dp), tint)
            Text(stringResource(tab.label), style = MaterialTheme.typography.labelLarge, color = tint,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
        }
    }
}
