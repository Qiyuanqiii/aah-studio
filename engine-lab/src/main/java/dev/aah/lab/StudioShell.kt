package dev.aah.lab

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal enum class StudioPage(val title: String, val symbol: StudioSymbol) {
    SESSION("对话", StudioSymbol.Chat),
    PROJECTS("工程", StudioSymbol.Folder),
    TASKS("任务", StudioSymbol.History),
    LIBRARY("作品", StudioSymbol.Layers),
}

@Composable
internal fun StudioDestinations(
    page: StudioPage,
    showNavigation: Boolean,
    onPage: (StudioPage) -> Unit,
    content: @Composable () -> Unit,
) {
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    Surface(modifier = Modifier.studioWindowBackground(), color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground) {
        Column(Modifier.fillMaxSize().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().weight(1f)) { content() }
            if (showNavigation && !keyboardVisible) {
                PhoneNavigation(page) { next ->
                    if (next != page) {
                        focus.clearFocus()
                        keyboard?.hide()
                        onPage(next)
                    }
                }
            }
        }
    }
}

// Keep editor and scroll state below a full-page destination without drawing an obscured workspace.
@Composable
internal fun StudioWorkspaceLayer(
    panel: Pair<StudioPage, String>?,
    overlays: @Composable (Pair<StudioPage, String>) -> Unit,
    active: Boolean = true,
    workspace: @Composable () -> Unit,
) {
    val panels = updateTransition(panel, "studio panels")
    Box(Modifier.fillMaxSize().studioActive(panel == null).drawWithContent {
        if (panels.currentState == null || panels.targetState == null) drawContent()
    }) {
        CompositionLocalProvider(LocalStudioActive provides (active && panel == null)) { workspace() }
    }
    CompositionLocalProvider(LocalStudioActive provides active) {
        StudioSwitch(panel, "studio panels", layered = true, transition = panels, keyOf = { it?.first },
            order = { it?.first?.ordinal ?: 0 }) { displayed ->
            if (displayed != null) overlays(displayed)
        }
    }
}

@Composable
internal fun StudioShell(
    page: StudioPage,
    target: String,
    targets: List<StudioProjectAction>,
    controlsEnabled: Boolean,
    onHistory: (() -> Unit)?,
    onNew: (() -> Unit)?,
    onSettings: () -> Unit,
    content: @Composable (StudioPage) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val state = rememberSaveableStateHolder()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val showHeader = WindowInsets.ime.getBottom(LocalDensity.current) == 0 || maxHeight >= 310.dp
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (showHeader) {
                Row(
                    Modifier.widthIn(max = 600.dp).fillMaxWidth()
                        .padding(start = 8.dp, end = 8.dp, top = 3.dp, bottom = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (page == StudioPage.SESSION) {
                        StudioTarget(target, targets, controlsEnabled, Modifier.weight(1f))
                        if (onHistory != null) StudioIconButton(StudioSymbol.History, "历史对话",
                            enabled = controlsEnabled, onClick = onHistory)
                        if (onNew != null) StudioIconButton(StudioSymbol.Edit, "新对话",
                            enabled = controlsEnabled, onClick = onNew)
                    } else {
                        Text(page.title, Modifier.weight(1f).padding(start = 12.dp).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge, color = colors.onBackground)
                    }
                    StudioIconButton(StudioSymbol.Settings, "设置", onClick = onSettings)
                }
            }
            StudioSwitch(page, "phone destinations", Modifier.weight(1f).fillMaxWidth(),
                order = { it.ordinal }) { destination ->
                state.SaveableStateProvider(destination.name) { content(destination) }
            }
        }
    }
}

@Composable
private fun PhoneNavigation(page: StudioPage, onPage: (StudioPage) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val shape = RoundedCornerShape(22.dp)
    val position by animateFloatAsState(page.ordinal.toFloat(),
        spring(dampingRatio = 1f, stiffness = 540f), label = "navigation indicator")
    Surface(
        modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 3.dp, bottom = 7.dp),
        shape = shape,
        color = visual.track,
    ) {
        Row(
            Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 5.dp, vertical = 4.dp)
                .drawBehind {
                    val slot = size.width / StudioPage.entries.size
                    val center = slot * (position + .5f)
                    val x = if (layoutDirection == LayoutDirection.Rtl) size.width - center else center
                    val pill = minOf(52.dp.toPx(), slot)
                    val topLeft = Offset(x - pill / 2, 4.dp.toPx())
                    val indicator = Size(pill, 27.dp.toPx())
                    val radius = CornerRadius(14.dp.toPx())
                    drawRoundRect(visual.segment, topLeft, indicator, radius)
                    if (visual.segmentBorder.alpha > 0f) {
                        drawRoundRect(visual.segmentBorder, topLeft, indicator, radius, style = Stroke(1.dp.toPx()))
                    }
                },
            verticalAlignment = Alignment.Top,
        ) {
            StudioPage.entries.forEach { destination ->
                val active = page == destination
                val iconScale by animateFloatAsState(if (active) 1.06f else 1f,
                    spring(dampingRatio = .88f, stiffness = 850f), label = "selected destination")
                val tint by animateColorAsState(
                    if (active) visual.onSegment else colors.onSurfaceVariant,
                    tween(160), label = "destination ink",
                )
                Column(
                    Modifier.weight(1f).heightIn(min = 54.dp)
                        .studioControl(shape, selected = active, role = Role.Tab, pressedScale = .94f) {
                            onPage(destination)
                        }
                        .padding(top = 4.dp, bottom = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Top,
                ) {
                    Box(
                        Modifier.size(width = 52.dp, height = 27.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        StudioMark(destination.symbol, Modifier.size(20.dp).graphicsLayer {
                            scaleX = iconScale
                            scaleY = iconScale
                        }, tint)
                    }
                    Spacer(Modifier.height(1.dp))
                    // The label is below the pill. A pale mist indicator needs dark ink only inside it.
                    Text(destination.title, style = MaterialTheme.typography.labelMedium,
                        color = when {
                            visual.mode != StudioThemeMode.MIST -> tint
                            active -> visual.onSelection
                            else -> colors.onSurfaceVariant
                        },
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
internal fun PhoneProjectCard(
    title: String,
    detail: String?,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val shape = if (visual.mode == StudioThemeMode.NATIVE) RoundedCornerShape(23.dp) else MaterialTheme.shapes.large
    Box(
        Modifier.widthIn(max = 476.dp).fillMaxWidth()
            .studioControl(shape, enabled = enabled, pressedScale = .982f, onClick = onClick)
            .alpha(if (enabled) 1f else .62f)
            .background(visual.panel, shape).border(1.dp, colors.outlineVariant, shape),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 92.dp).padding(start = 18.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!detail.isNullOrBlank()) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            FolderIllustration(Modifier.size(width = 62.dp, height = 60.dp))
            StudioMark(StudioSymbol.Chevron, Modifier.size(16.dp), colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun FolderIllustration(modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val folderLight = colors.primary.copy(alpha = .40f).compositeOver(colors.surface)
    val folderShade = colors.primary.copy(alpha = .60f).compositeOver(colors.surface)
    Canvas(modifier) {
        scale(size.width / 80f, size.height / 80f, pivot = Offset.Zero) {
            rotate(-8f, Offset(42f, 41f)) {
                val back = Path().apply {
                    moveTo(9f, 56f)
                    lineTo(9f, 26f)
                    quadraticTo(9f, 21f, 14f, 21f)
                    lineTo(30f, 21f)
                    quadraticTo(33f, 21f, 36f, 24f)
                    lineTo(41f, 29f)
                    lineTo(66f, 29f)
                    quadraticTo(71f, 29f, 71f, 34f)
                    lineTo(71f, 57f)
                    quadraticTo(71f, 63f, 65f, 63f)
                    lineTo(15f, 63f)
                    quadraticTo(9f, 63f, 9f, 56f)
                    close()
                }
                drawOval(Color.Black.copy(alpha = .12f), Offset(8f, 55f), Size(64f, 14f))
                drawPath(back, folderShade)
                drawRoundRect(colors.surfaceContainerHighest, Offset(18f, 25f), Size(42f, 28f), CornerRadius(3f))
                rotate(7f, Offset(48f, 35f)) {
                    drawRoundRect(colors.surfaceBright, Offset(33f, 23f), Size(31f, 30f), CornerRadius(3f))
                    drawRoundRect(colors.outline, Offset(39f, 29f), Size(15f, 2f), CornerRadius(1f))
                    drawRoundRect(colors.outlineVariant, Offset(39f, 34f), Size(10f, 2f), CornerRadius(1f))
                }
                val front = Path().apply {
                    moveTo(11f, 37f)
                    lineTo(68f, 37f)
                    quadraticTo(73f, 37f, 73f, 42f)
                    lineTo(69f, 59f)
                    quadraticTo(68f, 64f, 63f, 64f)
                    lineTo(15f, 64f)
                    quadraticTo(10f, 64f, 9f, 59f)
                    lineTo(6f, 43f)
                    quadraticTo(5f, 37f, 11f, 37f)
                    close()
                }
                drawPath(front, Brush.verticalGradient(
                    listOf(folderLight, folderShade), startY = 37f, endY = 64f,
                ))
                drawRoundRect(Color.White.copy(alpha = .68f), Offset(18f, 48f), Size(15f, 3f), CornerRadius(1.5f))
            }
        }
    }
}

@Composable
internal fun StudioIconButton(
    symbol: StudioSymbol,
    label: String,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    fill: Color = Color.Transparent,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    rim: Color = Color.Transparent,
) {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    // Adapt UC v2/styles.css .v2-send-button:disabled and the sketchbook ink override.
    // Keep native / high-contrast behavior and disabled input semantics unchanged.
    val mutedSend = !enabled && symbol == StudioSymbol.Send &&
        visual.mode != StudioThemeMode.NATIVE && !visual.highContrast
    val ink by animateColorAsState(when {
        enabled -> tint
        mutedSend -> visual.composerMuted
        else -> colors.onSurface.copy(alpha = .38f)
    }, tween(145), label = "icon tint")
    val surface by animateColorAsState(when {
        mutedSend -> visual.disabledSendBackground
        enabled || fill == Color.Transparent -> fill
        else -> colors.onSurface.copy(alpha = .12f)
    }, tween(155), label = "icon surface")
    val edge = when {
        mutedSend && visual.mode == StudioThemeMode.SKETCHBOOK ->
            Modifier.border(1.5.dp, visual.composerMuted, CircleShape)
        enabled && rim.alpha > 0f -> Modifier.border(1.dp, rim, CircleShape)
        else -> Modifier
    }
    Box(
        modifier.size(48.dp).semantics { contentDescription = label }
            .studioControl(CircleShape, enabled = enabled, pressedScale = .91f, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(40.dp).background(surface, CircleShape).then(edge),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(symbol, transitionSpec = {
                (scaleIn(tween(175, easing = StudioEase), initialScale = .72f) + fadeIn(tween(140, 35))
                    togetherWith scaleOut(tween(95), targetScale = .78f) + fadeOut(tween(90))).using(null)
            }, label = "icon change") { icon ->
                StudioMark(icon, Modifier.size(20.dp), ink)
            }
        }
    }
}
