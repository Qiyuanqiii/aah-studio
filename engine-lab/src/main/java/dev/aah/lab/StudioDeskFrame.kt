package dev.aah.lab

import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class DeskTab(val title: String, val symbol: StudioSymbol) {
    SESSION("会话", StudioSymbol.Chat),
    FILES("文件", StudioSymbol.Files),
    BUILD("构建", StudioSymbol.Build),
}

@Composable
internal fun StudioDeskFrame(
    projectName: String?,
    taskTitle: String,
    tab: DeskTab,
    onTab: (DeskTab) -> Unit,
    onNew: () -> Unit,
    onOpen: () -> Unit,
    onSettings: () -> Unit,
    canChangeProject: Boolean,
    drafting: Boolean,
    onRestore: () -> Unit,
    content: @Composable (DeskTab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val name = projectName?.takeIf { it.isNotBlank() }
    Surface(Modifier.fillMaxSize(), color = colors.surface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val narrow = maxWidth < 940.dp
            val compact = maxHeight < 420.dp
            Row(Modifier.fillMaxSize()) {
                DeskSidebar(
                    projectName = name,
                    taskTitle = taskTitle,
                    activeTask = !drafting && tab == DeskTab.SESSION,
                    onTask = { if (drafting) onRestore() else onTab(DeskTab.SESSION) },
                    onNew = onNew,
                    onOpen = onOpen,
                    onSettings = onSettings,
                    canChangeProject = canChangeProject,
                    compact = compact,
                    modifier = Modifier.width(if (narrow) 188.dp else 228.dp).fillMaxHeight(),
                )
                Spacer(Modifier.width(1.dp).fillMaxHeight().background(colors.outlineVariant))
                DeskMainPane(
                    name, taskTitle, drafting, tab, onTab,
                    inset = if (narrow) 20.dp else 38.dp,
                    compact = compact,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    content = content,
                )
            }
        }
    }
}

@Composable
private fun DeskSidebar(
    projectName: String?,
    taskTitle: String,
    activeTask: Boolean,
    onTask: () -> Unit,
    onNew: () -> Unit,
    onOpen: () -> Unit,
    onSettings: () -> Unit,
    canChangeProject: Boolean,
    compact: Boolean,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    var expanded by rememberSaveable(projectName) { mutableStateOf(true) }
    BoxWithConstraints(modifier.background(colors.surfaceContainerLow)) {
        val railHeight = maxHeight
        Column(
            Modifier.fillMaxWidth().verticalScroll(scroll).heightIn(min = railHeight)
                .padding(horizontal = 12.dp, vertical = if (compact) 8.dp else 15.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DeskBrandMark(32.dp)
                Text("AAH Studio", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(if (compact) 8.dp else 16.dp))
            DeskNewTask(canChangeProject, onNew)
            Spacer(Modifier.height(if (compact) 12.dp else 26.dp))
            Text(
                "工程", Modifier.padding(horizontal = 10.dp).semantics { heading() },
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            if (projectName != null) {
                val hasTask = taskTitle.isNotBlank()
                val disclosure by animateFloatAsState(
                    if (expanded) 0f else -90f, tween(150), label = "project disclosure",
                )
                val expand = if (hasTask) {
                    Modifier.clickable(role = Role.Button) { expanded = !expanded }
                        .semantics { stateDescription = if (expanded) "已展开" else "已折叠" }
                } else Modifier
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
                        .then(expand).padding(horizontal = 8.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(30.dp).background(colors.primaryContainer, RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        StudioMark(StudioSymbol.FolderOpen, Modifier.size(18.dp), colors.onPrimaryContainer)
                    }
                    Text(projectName, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (hasTask) {
                        StudioMark(StudioSymbol.Down, Modifier.size(14.dp).rotate(disclosure), colors.onSurfaceVariant)
                    }
                }
            }
            AnimatedVisibility(
                visible = taskTitle.isNotBlank() && (projectName == null || expanded),
                enter = expandVertically(tween(165)) + fadeIn(tween(130)),
                exit = shrinkVertically(tween(145)) + fadeOut(tween(95)),
            ) {
                DeskSessionItem(taskTitle, activeTask, onTask, indent = projectName != null)
            }
            DeskSidebarAction(StudioSymbol.FolderOpen, "打开工程", onOpen, canChangeProject)
            Spacer(Modifier.weight(1f).heightIn(min = 12.dp))
            HorizontalDivider(color = colors.outlineVariant)
            DeskSidebarAction(StudioSymbol.Settings, "模型设置", onSettings)
            DeskDevice()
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
        when {
            !enabled -> colors.surfaceContainerHigh
            pressed -> colors.onPrimaryContainer
            else -> colors.primary
        },
        tween(120),
        label = "new task background",
    )
    val foreground = when {
        !enabled -> colors.onSurfaceVariant
        pressed -> colors.primaryContainer
        else -> colors.onPrimary
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = Modifier.fillMaxWidth(),
        color = background,
        contentColor = foreground,
        shape = RoundedCornerShape(10.dp),
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(horizontal = 13.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StudioMark(StudioSymbol.Plus, Modifier.size(19.dp))
            Text("新任务", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun DeskSessionItem(taskTitle: String, active: Boolean, onClick: () -> Unit, indent: Boolean) {
    val colors = MaterialTheme.colorScheme
    val tint by animateColorAsState(
        if (active) colors.onPrimaryContainer else colors.onSurfaceVariant, tween(150), label = "session label",
    )
    val highlight by animateColorAsState(
        if (active) colors.primaryContainer else Color.Transparent, tween(150), label = "session selection",
    )
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(start = if (indent) 22.dp else 0.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (indent) Spacer(Modifier.fillMaxHeight().width(1.dp).background(colors.outlineVariant))
        Row(
            Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).background(highlight)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { if (active) stateDescription = "当前会话" }
                .padding(horizontal = 9.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StudioMark(StudioSymbol.Chat, Modifier.size(17.dp), tint)
            Text(taskTitle, color = tint, style = MaterialTheme.typography.bodySmall, maxLines = 2,
                overflow = TextOverflow.Ellipsis, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
        }
    }
}

@Composable
private fun DeskSidebarAction(symbol: StudioSymbol, title: String, onClick: () -> Unit, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val tint = if (enabled) colors.onSurfaceVariant else colors.onSurface.copy(alpha = 0.38f)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StudioMark(symbol, Modifier.size(18.dp), tint)
        Text(title, style = MaterialTheme.typography.labelLarge, color = tint)
    }
}

@Composable
private fun DeskDevice() {
    val colors = MaterialTheme.colorScheme
    val model = Build.MODEL.trim().ifBlank { "Android 设备" }
    val system = listOfNotNull(
        Build.VERSION.RELEASE.takeIf { it.isNotBlank() }?.let { "Android $it" },
        Build.SUPPORTED_ABIS.firstOrNull()?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(colors.surfaceContainer)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StudioMark(StudioSymbol.Device, Modifier.size(18.dp), colors.onSurfaceVariant)
        Column {
            Text(model, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (system.isNotEmpty()) {
                Text(system, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun DeskMainPane(
    projectName: String?,
    taskTitle: String,
    drafting: Boolean,
    tab: DeskTab,
    onTab: (DeskTab) -> Unit,
    inset: Dp,
    compact: Boolean,
    modifier: Modifier,
    content: @Composable (DeskTab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val tabState = rememberSaveableStateHolder()
    val heading = when (tab) {
        DeskTab.SESSION -> if (drafting || taskTitle.isBlank()) "新任务" else taskTitle
        DeskTab.FILES -> "工程文件"
        DeskTab.BUILD -> "本机构建"
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = inset),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StudioMark(
                    if (projectName == null) StudioSymbol.Workspace else StudioSymbol.Folder,
                    Modifier.size(18.dp),
                    colors.primary,
                )
                Text(
                    projectName ?: "工作区", style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant,
                )
            }
            DeskTabs(tab, onTab)
        }
        HorizontalDivider(color = colors.outlineVariant)
        Column(Modifier.widthIn(max = 940.dp).fillMaxWidth().weight(1f).padding(horizontal = inset)) {
            Text(
                heading,
                Modifier.padding(top = if (compact) 9.dp else 26.dp, bottom = if (compact) 4.dp else 12.dp)
                    .semantics { heading() },
                style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            AnimatedContent(
                targetState = tab,
                modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds(),
                contentAlignment = Alignment.TopStart,
                transitionSpec = {
                    val direction = if (targetState.ordinal > initialState.ordinal) 1 else -1
                    val enter = fadeIn(tween(175)) + slideInHorizontally(
                        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
                    ) { width -> (width / 32).coerceAtMost(32) * direction }
                    val exit = fadeOut(tween(105)) + slideOutHorizontally(tween(140)) { width ->
                        -(width / 42).coerceAtMost(24) * direction
                    }
                    (enter togetherWith exit).using(SizeTransform(clip = false))
                },
                label = "workspace pane",
            ) { displayedTab ->
                val visible = displayedTab == tab
                val interaction = if (visible) Modifier else Modifier
                    .clearAndSetSemantics { hideFromAccessibility() }
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                        }
                    }
                Box(Modifier.fillMaxSize().then(interaction), propagateMinConstraints = true) {
                    tabState.SaveableStateProvider(displayedTab.name) { content(displayedTab) }
                }
            }
        }
    }
}

@Composable
private fun DeskTabs(active: DeskTab, onTab: (DeskTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tabWidth = 83.dp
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
