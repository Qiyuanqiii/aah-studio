package dev.aah.lab

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.res.stringResource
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
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.withSaveLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

internal enum class StudioPage(@androidx.annotation.StringRes val label: Int, val symbol: StudioSymbol) {
    SESSION(R.string.studio_home_chat, StudioSymbol.Chat),
    PROJECTS(R.string.studio_home_projects, StudioSymbol.Folder),
    TASKS(R.string.studio_home_tasks, StudioSymbol.History),
    LIBRARY(R.string.studio_home_library, StudioSymbol.Layers),
}

@Composable
internal fun StudioDestinations(
    page: StudioPage,
    showNavigation: Boolean,
    onPage: (StudioPage) -> Unit,
    useWallpaper: Boolean = false,
    photo: StudioPhotoFrame? = null,
    showLandscape: Boolean = true,
    content: @Composable () -> Unit,
) {
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // Only this real window uses the system-composited layer, never the settings thumbnail.
    val backdrop = if (useWallpaper) Modifier.wallpaperSystemBars() else Modifier.studioWindowBackground()
    Surface(modifier = backdrop, color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground) {
        CompositionLocalProvider(LocalStudioSystemWallpaperVisible provides useWallpaper) {
            // Keep the illustration stationary behind the dock, navigation and page transitions.
            // Imported photos still belong only to the measured, user-cropped workspace.
            Box(Modifier.fillMaxSize()) {
                StudioSceneContent(showArt = showLandscape && photo == null) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.fillMaxWidth().weight(1f)) {
                            CompositionLocalProvider(LocalStudioPhoto provides photo, content = content)
                        }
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
        }
    }
}

// The workspace draws edge-to-edge. Keep system icons legible outside safeDrawingPadding too.
@Composable
private fun Modifier.wallpaperSystemBars(): Modifier {
    val visual = LocalStudioVisuals.current
    val alpha = systemWallpaperBacking(visual.mode, LocalStudioSystemWallpaper.current.brightness)
    if (alpha == 0f) return this
    val color = visual.colors.background.copy(alpha = alpha)
    val bars = WindowInsets.systemBars
    return drawBehind {
        val top = bars.getTop(this).toFloat()
        val bottom = bars.getBottom(this).toFloat()
        val left = bars.getLeft(this, layoutDirection).toFloat()
        val right = bars.getRight(this, layoutDirection).toFloat()
        drawRect(color, size = Size(size.width, top))
        drawRect(color, Offset(0f, size.height - bottom), Size(size.width, bottom))
        drawRect(color, size = Size(left, size.height))
        drawRect(color, Offset(size.width - right, 0f), Size(right, size.height))
    }
}

internal fun studioMasksMovingGlassPanels(mode: StudioThemeMode, highContrast: Boolean, moving: Boolean) =
    mode == StudioThemeMode.MIST && !highContrast && moving

// Keep editor and scroll state below a full-page destination without drawing an obscured workspace.
@Composable
internal fun StudioWorkspaceLayer(
    panel: Pair<StudioPage, String>?,
    overlays: @Composable (Pair<StudioPage, String>) -> Unit,
    active: Boolean = true,
    workspace: @Composable () -> Unit,
) {
    val panels = updateTransition(panel, "studio panels")
    val visuals = LocalStudioVisuals.current
    val layeredGlass = studioMasksMovingGlassPanels(
        visuals.mode, visuals.highContrast, panels.isRunning || panels.currentState != panel,
    )
    Box(
        Modifier.fillMaxSize().then(if (layeredGlass) {
            // Only the moving foregrounds belong to this layer. Clearing it cannot erase the
            // window-sized backdrop (or any app-owned wallpaper scrim) behind this stack.
            Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        } else Modifier),
    ) {
        Box(Modifier.fillMaxSize().studioActive(panel == null).drawWithContent {
            if (panels.currentState == null || panels.targetState == null) drawContent()
        }) {
            CompositionLocalProvider(LocalStudioActive provides (active && panel == null)) { workspace() }
        }
        CompositionLocalProvider(LocalStudioActive provides active) {
            StudioSwitch(panel, "studio panels", layered = true, transition = panels, keyOf = { it?.first },
                order = { it?.first?.ordinal ?: 0 }) { displayed ->
                if (displayed != null) {
                    Box(
                        Modifier.fillMaxSize().then(if (layeredGlass) Modifier.drawWithContent {
                            // Draw order is the slide's Z order, including back and interrupted
                            // transitions. Erase only the part of the lower foreground covered
                            // by this pane; exposed content and the stationary backdrop remain.
                            drawRect(Color.Transparent, blendMode = BlendMode.Clear)
                            drawContent()
                        } else Modifier),
                        propagateMinConstraints = true,
                    ) { overlays(displayed) }
                }
            }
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
    onFind: (() -> Unit)?,
    onNew: (() -> Unit)?,
    onWorkspaceSize: (IntSize) -> Unit,
    onSettings: () -> Unit,
    content: @Composable (StudioPage) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val state = rememberSaveableStateHolder()
    BoxWithConstraints(Modifier.fillMaxSize().onSizeChanged(onWorkspaceSize)) {
        val showHeader = WindowInsets.ime.getBottom(LocalDensity.current) == 0 || maxHeight >= 310.dp
        val compact = maxWidth < 360.dp
        StudioSceneContent {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (showHeader) {
                    Row(
                        Modifier.widthIn(max = 536.dp).fillMaxWidth()
                            .padding(horizontal = if (compact) 8.dp else 14.dp, vertical = 4.dp)
                            .studioGlass(StudioGlassRole.Toolbar).padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (page == StudioPage.SESSION) {
                            StudioTarget(target, targets, controlsEnabled, Modifier.weight(1f))
                            if (onFind != null) StudioIconButton(StudioSymbol.Search,
                                stringResource(R.string.studio_home_search_chat), onClick = onFind)
                            if (onHistory != null) StudioIconButton(StudioSymbol.History,
                                stringResource(R.string.studio_chat_history), enabled = controlsEnabled, onClick = onHistory)
                            if (onNew != null) StudioIconButton(StudioSymbol.Edit,
                                stringResource(R.string.studio_home_new_chat), enabled = controlsEnabled, onClick = onNew)
                            if (!compact && (onHistory != null || onFind != null || onNew != null)) {
                                Spacer(Modifier.width(1.dp).height(16.dp).background(colors.outline))
                            }
                        } else {
                            Text(stringResource(page.label), Modifier.weight(1f).padding(start = 12.dp).semantics { heading() },
                                style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
                        }
                        StudioIconButton(StudioSymbol.Settings, stringResource(R.string.studio_settings_title), onClick = onSettings)
                    }
                }
                StudioSwitch(page, "phone destinations", Modifier.weight(1f).fillMaxWidth(),
                    order = { it.ordinal }) { destination ->
                    state.SaveableStateProvider(destination.name) { content(destination) }
                }
            }
        }
    }
}

@Composable
private fun PhoneNavigation(page: StudioPage, onPage: (StudioPage) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val shape = RoundedCornerShape(15.dp)
    val density = LocalDensity.current
    val track = remember { PhoneNavPlacement() }
    val target = StudioPhoneNavEdges.at(page.ordinal)
    val edges = remember { mutableStateOf(target) }
    val inkStyle = visual.mode == StudioThemeMode.SKETCHBOOK && !visual.highContrast
    val cursor = if (inkStyle) visual.segment else colors.onSurface
    val activeInk = if (inkStyle) visual.onSegment else colors.surface
    val border = inkStyle && visual.segmentBorder.alpha > 0f
    LaunchedEffect(page) {
        val from = edges.value
        if (from == target) return@LaunchedEffect
        if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
            edges.value = target
        } else {
            val rebound = with(density) {
                val slot = track.coordinates?.size?.width?.let { it.toFloat() / StudioPage.entries.size }
                    ?: 80.dp.toPx()
                (3.dp.toPx() / slot.coerceAtLeast(1f)).coerceAtMost(.08f)
            }
            // Cancellation leaves the latest drawn edges intact for the next destination.
            animate(0f, 1f, animationSpec = tween(296, easing = LinearEasing)) { progress, _ ->
                edges.value = studioPhoneNavFrame(from, page.ordinal, progress, rebound)
            }
        }
    }
    Box(
        Modifier.widthIn(max = 460.dp).fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 3.dp, bottom = 7.dp)
            .studioGlass(StudioGlassRole.Dock),
    ) {
        Row(
            Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 5.dp, vertical = 4.dp)
                .onPlaced { track.coordinates = it }
                .drawBehind {
                    val indicator = phoneNavIndicator(edges.value, size, layoutDirection, border)
                    drawRoundRect(cursor, indicator.topLeft, indicator.size, indicator.radius)
                    if (border) {
                        drawRoundRect(visual.segmentBorder, indicator.topLeft, indicator.size,
                            indicator.radius, style = Stroke(1.dp.toPx()))
                    }
                },
            verticalAlignment = Alignment.Top,
        ) {
            StudioPage.entries.forEach { destination ->
                val active = page == destination
                val artwork = remember { PhoneNavPlacement() }
                val iconScale by animateFloatAsState(if (active) 1.06f else 1f,
                    spring(dampingRatio = .88f, stiffness = 850f), label = "selected destination")
                val tint = if (active) activeInk else colors.onSurfaceVariant
                val movingTint = if (active) colors.onSurfaceVariant else activeInk
                Column(
                    Modifier.weight(1f).heightIn(min = 54.dp)
                        .studioControl(shape, selected = active, role = Role.Tab, pressedScale = .94f) {
                            onPage(destination)
                        }
                        .onPlaced { artwork.coordinates = it }
                        .phoneNavInk(track, artwork, edges, target, border, active, movingTint)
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
                    Text(stringResource(destination.label), style = MaterialTheme.typography.labelMedium,
                        color = tint,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        textAlign = TextAlign.Center)
                }
            }
        }
    }
}

private class PhoneNavPlacement(var coordinates: LayoutCoordinates? = null)

// Logical slot coordinates of the moving left/right edges, before RTL mirroring.
// Both are the destination ordinal when settled; their difference is the extra width.
internal data class StudioPhoneNavEdges(val start: Float, val end: Float) {
    companion object {
        fun at(destination: Int) = StudioPhoneNavEdges(destination.toFloat(), destination.toFloat())
    }
}

private val PhoneNavLeadEase = CubicBezierEasing(.18f, .47f, .36f, 1f)
private val PhoneNavTrailEase = CubicBezierEasing(.37f, 0f, .40f, 1f)

internal fun studioPhoneNavFrame(
    from: StudioPhoneNavEdges, destination: Int, progress: Float, rebound: Float,
): StudioPhoneNavEdges {
    if (progress <= 0f) return from
    val target = StudioPhoneNavEdges.at(destination)
    if (progress >= 1f) return target

    val center = (from.start + from.end) / 2
    val toEnd = target.start >= center
    val squeezeAt = .76f
    if (progress >= squeezeAt) {
        // The trailing edge makes one short overshoot inward. Neither edge leaves
        // the destination, so the first/last tab rebound just like the middle tabs.
        val phase = (progress - squeezeAt) / (1f - squeezeAt)
        val hump = sin(PI * phase).toFloat()
        val squeeze = rebound * (abs(target.start - center) * 4f).coerceAtMost(1f) * hump * hump
        return if (toEnd) target.copy(start = target.start + squeeze)
        else target.copy(end = target.end - squeeze)
    }

    val travel = progress / squeezeAt
    val leading = PhoneNavLeadEase.transform(travel)
    val trailing = PhoneNavTrailEase.transform(travel)
    val start = from.start + (target.start - from.start) * if (toEnd) trailing else leading
    val end = from.end + (target.end - from.end) * if (toEnd) leading else trailing
    // Preserve the leading edge, but don't let a three-tab jump fill multiple slots.
    return if (toEnd) StudioPhoneNavEdges(maxOf(start, end - .46f), end)
    else StudioPhoneNavEdges(start, minOf(end, start + .46f))
}

private data class PhoneNavIndicator(val topLeft: Offset, val size: Size, val radius: CornerRadius)

private fun Density.phoneNavIndicator(
    edges: StudioPhoneNavEdges, viewport: Size, direction: LayoutDirection, border: Boolean,
): PhoneNavIndicator {
    val slot = viewport.width / StudioPage.entries.size
    val center = slot * ((edges.start + edges.end) / 2 + .5f)
    val x = if (direction == LayoutDirection.Rtl) viewport.width - center else center
    val line = if (border) 1.dp.toPx() else 0f
    val indicator = Size(
        (slot - 4.dp.toPx() - line + (edges.end - edges.start) * slot).coerceAtLeast(0f),
        (viewport.height - line).coerceAtLeast(0f),
    )
    return PhoneNavIndicator(Offset(x - indicator.width / 2, line / 2), indicator,
        CornerRadius(15.dp.toPx() - line / 2))
}

private fun Modifier.phoneNavInk(
    track: PhoneNavPlacement, artwork: PhoneNavPlacement, edges: State<StudioPhoneNavEdges>,
    target: StudioPhoneNavEdges, border: Boolean, active: Boolean, movingTint: Color,
) = drawWithCache {
    val outline = Path()
    val layerBounds = Rect(Offset.Zero, size)
    val paint = Paint().apply { colorFilter = ColorFilter.tint(movingTint) }
    onDrawWithContent {
        val frame = edges.value
        val bar = track.coordinates
        val art = artwork.coordinates
        if (frame == target || bar?.isAttached != true || art?.isAttached != true) {
            drawContent()
            return@onDrawWithContent
        }

        val indicator = phoneNavIndicator(frame, bar.size.toSize(), layoutDirection, border)
        val end = indicator.topLeft + Offset(indicator.size.width, indicator.size.height)
        val bounds = Rect(art.localPositionOf(bar, indicator.topLeft), art.localPositionOf(bar, end))
        if (!layerBounds.overlaps(bounds) || indicator.size.isEmpty()) {
            if (active) recolorPhoneNavArtwork(layerBounds, paint) else drawContent()
            return@onDrawWithContent
        }

        // Reuse the real rounded outline in artwork coordinates so a glyph
        // crossing the moving edge stays legible on both sides, including Mist.
        // This modifier is inside the tab's interaction layer: focus and ripple
        // are untouched, and there is still only one icon / label semantics node.
        val radius = CornerRadius(
            indicator.radius.x * bounds.width / indicator.size.width,
            indicator.radius.y * bounds.height / indicator.size.height,
        )
        outline.rewind()
        outline.addRoundRect(RoundRect(bounds, radius))
        val naturalClip = if (active) ClipOp.Intersect else ClipOp.Difference
        val tintedClip = if (active) ClipOp.Difference else ClipOp.Intersect
        clipPath(outline, naturalClip) { this@onDrawWithContent.drawContent() }
        clipPath(outline, tintedClip) { this@onDrawWithContent.recolorPhoneNavArtwork(layerBounds, paint) }
    }
}

private fun ContentDrawScope.recolorPhoneNavArtwork(bounds: Rect, paint: Paint) {
    drawIntoCanvas { canvas -> canvas.withSaveLayer(bounds, paint) { drawContent() } }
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
            .studioGlass(StudioGlassRole.Panel, shape = shape),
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
                if (icon == StudioSymbol.Send) {
                    // The source arrow auto-mirrors. Rotate it toward the top in both directions.
                    val angle = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -90f else 90f
                    StudioMark(StudioSymbol.Back, Modifier.size(20.dp).graphicsLayer { rotationZ = angle }, ink)
                } else StudioMark(icon, Modifier.size(20.dp), ink)
            }
        }
    }
}
