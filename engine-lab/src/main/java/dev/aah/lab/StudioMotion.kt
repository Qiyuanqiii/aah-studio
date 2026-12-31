package dev.aah.lab

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterIsInstance
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

internal val StudioEase = CubicBezierEasing(.2f, 0f, 0f, 1f)
internal val LocalStudioActive = compositionLocalOf { true }

@Composable
internal fun studioSelectionShape(): Shape {
    val visual = LocalStudioVisuals.current
    return if (visual.mode == StudioThemeMode.SKETCHBOOK && !visual.highContrast)
        RoundedCornerShape(2.dp, 9.dp, 7.dp, 3.dp)
    else MaterialTheme.shapes.medium
}

/** UC v2 uses an inset edge, never a layout-changing border. Mirror the ink rail in RTL. */
@Composable
internal fun Modifier.studioSelectionEdge(selected: Boolean, shape: Shape): Modifier {
    val visual = LocalStudioVisuals.current
    if (!selected || visual.mode == StudioThemeMode.NATIVE) return this
    if (visual.mode != StudioThemeMode.SKETCHBOOK || visual.highContrast)
        return border(1.dp, visual.selectionBorder, shape)
    return clip(shape).drawWithContent {
        drawContent()
        val width = 3.dp.toPx()
        val x = if (layoutDirection == LayoutDirection.Rtl) size.width - width else 0f
        drawRect(visual.selectionBorder, Offset(x, 0f), Size(width, size.height))
    }
}

@Composable
internal fun Modifier.studioFocusRing(
    interactions: InteractionSource, shape: Shape, enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.primary,
): Modifier {
    val focused by interactions.collectIsFocusedAsState()
    return if (enabled && focused) border(2.dp, color, shape) else this
}

/** Apply inside clickable/selectable: only the contents move, never the hit box or focus ring. */
@Composable
internal fun Modifier.studioPressScale(
    interactions: InteractionSource, enabled: Boolean = true, pressedScale: Float = .96f,
): Modifier {
    if (!enabled) return this
    val scale = remember(interactions, pressedScale) { Animatable(1f) }
    LaunchedEffect(scale) { scale.trackStudioPress(interactions, pressedScale) }
    return graphicsLayer { scaleX = scale.value; scaleY = scale.value }
}

internal suspend fun Animatable<Float, AnimationVector1D>.trackStudioPress(
    interactions: InteractionSource, pressedScale: Float,
) {
    val motion = coroutineContext[MotionDurationScale]
    interactions.interactions.filterIsInstance<PressInteraction>().collectLatest { event ->
        // A quick tap can start and end in the same frame. Finish its visual press only;
        // actions are still dispatched by Compose immediately. A new event cancels this one.
        when {
            motion?.scaleFactor == 0f -> snapTo(1f)
            event is PressInteraction.Press -> animateTo(pressedScale, tween(75, easing = StudioEase))
            event is PressInteraction.Release -> {
                if (value > pressedScale) animateTo(pressedScale, tween(55, easing = StudioEase))
                animateTo(1f, spring(dampingRatio = .88f, stiffness = 900f))
            }
            event is PressInteraction.Cancel -> animateTo(1f, tween(80))
        }
    }
}

@Composable
internal fun Modifier.studioControl(
    shape: Shape, selected: Boolean? = null, enabled: Boolean = true, role: Role = Role.Button,
    pressedScale: Float = .96f, focusColor: Color = MaterialTheme.colorScheme.primary,
    onClickLabel: String? = null, onClick: () -> Unit,
): Modifier {
    val interactions = remember { MutableInteractionSource() }
    val base = clip(shape).studioFocusRing(interactions, shape, enabled, focusColor)
    val touch = if (selected == null) {
        base.clickable(interactionSource = interactions, indication = ripple(), enabled = enabled,
            onClickLabel = onClickLabel, role = role, onClick = onClick)
    } else {
        base.selectable(selected, interactionSource = interactions, indication = ripple(), enabled = enabled,
            role = role, onClick = onClick)
    }
    return touch.studioPressScale(interactions, enabled, pressedScale)
}

// Outgoing content is draw-only: a previously focused button must not receive Enter behind a panel.
internal fun Modifier.studioActive(active: Boolean) = if (active) this else
    focusProperties { canFocus = false }
        // A nested scroll/focus group can retain a descendant's focus until disposal.
        .onPreviewKeyEvent {
            when (it.key) {
                Key.Enter, Key.NumPadEnter, Key.Spacebar, Key.DirectionCenter -> true
                else -> false
            }
        }
        .clearAndSetSemantics { hideFromAccessibility() }.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }

/** Peers share a short horizontal axis. A child page moves over its parent and reverses on back. */
@Composable
internal fun <T> StudioSwitch(
    target: T,
    label: String,
    modifier: Modifier = Modifier.fillMaxSize(),
    layered: Boolean = false,
    keyOf: (T) -> Any? = { it },
    order: (T) -> Int,
    transition: Transition<T> = updateTransition(target, label),
    content: @Composable (T) -> Unit,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    transition.AnimatedContent(
        contentKey = keyOf, modifier = modifier.clipToBounds(),
        transitionSpec = {
            val forward = order(targetState) >= order(initialState)
            val sign = if (forward xor rtl) 1 else -1
            if (layered) {
                // Translate opaque pages together, without a screen-sized alpha buffer.
                val duration = if (forward) 290 else 245
                val ease = if (forward) StudioEase else FastOutSlowInEasing
                val enter = slideInHorizontally(tween(duration, easing = ease)) { sign * if (forward) it else it / 9 }
                val exit = slideOutHorizontally(tween(duration, easing = ease)) { -sign * if (forward) it / 9 else it }
                (enter togetherWith exit).apply { targetContentZIndex = if (forward) 1f else -1f }.using(null)
            } else {
                val enter = slideInHorizontally(tween(225, easing = StudioEase)) { sign * it / 13 } +
                    fadeIn(tween(145, delayMillis = 65))
                val exit = slideOutHorizontally(tween(125)) { -sign * it / 18 } + fadeOut(tween(90))
                (enter togetherWith exit).using(null)
            }
        },
    ) { displayed ->
        val current = keyOf(displayed) == keyOf(target)
        CompositionLocalProvider(LocalStudioActive provides (current && LocalStudioActive.current)) {
            Box(Modifier.fillMaxSize().studioActive(current), propagateMinConstraints = true) {
                content(displayed)
            }
        }
    }
}

/** Both the moving indicator and the scroll target use the actual, unscaled item bounds. */
@Composable
internal fun StudioSelectionStrip(
    count: Int, selected: Int, modifier: Modifier = Modifier, spacing: Dp = 0.dp,
    recoil: Dp = 0.dp, frame: StudioSelectionFrame? = null,
    indicator: DrawScope.(Rect) -> Unit, item: @Composable (Int, Modifier) -> Unit,
) {
    val scroll = rememberScrollState()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val bounds = remember(count) { mutableStateMapOf<Int, Rect>() }
    val target = bounds[selected]
    target?.let { rect ->
        LaunchedEffect(selected, rect, scroll.viewportSize, scroll.maxValue, rtl) {
            val destination = studioSelectionScroll(scroll.value, scroll.viewportSize, scroll.maxValue,
                rect.left.roundToInt(), rect.right.roundToInt(), rtl)
            if (destination != scroll.value) scroll.animateScrollTo(destination, tween(200, easing = StudioEase))
        }
    }
    val highlight = if (recoil > 0.dp) animateStudioSelectionMotion(selected, target, recoil)
    else target?.let {
        animateRectAsState(it, spring(dampingRatio = 1f, stiffness = 650f), label = "selected option")
    }
    if (frame != null) {
        val settled = rememberUpdatedState(target)
        SideEffect {
            frame.geometry = highlight
            frame.settled = settled
        }
    }
    val placement = if (frame != null) Modifier.onPlaced { frame.stripCoordinates = it } else Modifier
    Row(modifier.horizontalScroll(scroll).selectableGroup().then(placement).drawBehind {
        // onPlaced may already know the bounds before the first animation frame.
        // Draw the selected fill in that same pass so inverse text always has a backing.
        bounds[selected]?.let { indicator(highlight?.value ?: it) }
    }, horizontalArrangement = Arrangement.spacedBy(spacing)) {
        repeat(count) { i ->
            item(i, Modifier.onPlaced { bounds[i] = Rect(it.positionInParent(), it.size.toSize()) })
        }
    }
}

@Composable
internal fun StudioChoices(
    labels: List<String>, selected: Int, enabled: Boolean = true, role: Role = Role.Tab,
    modifier: Modifier = Modifier, choose: (Int) -> Unit,
) {
    if (role == Role.RadioButton) {
        FlowRow(modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            labels.forEachIndexed { i, label ->
                StudioChoiceRow(label, null, i == selected, enabled = enabled, compact = true) { choose(i) }
            }
        }
        return
    }
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val native = visual.mode == StudioThemeMode.NATIVE
    val mist = visual.mode == StudioThemeMode.MIST
    val frame = if (enabled && mist) remember { StudioSelectionFrame() } else null
    val fill = if (enabled) visual.segment else colors.onSurface.copy(alpha = .12f)
    val shape = when (visual.mode) {
        StudioThemeMode.NATIVE -> RoundedCornerShape(15.dp)
        StudioThemeMode.SKETCHBOOK -> if (visual.highContrast) RoundedCornerShape(8.dp)
            else RoundedCornerShape(7.dp, 5.dp, 8.dp, 5.dp)
        else -> RoundedCornerShape(8.dp)
    }
    val track = if (native) modifier else modifier.drawBehind {
        val y = 2.dp.toPx()
        drawRoundRect(visual.track, Offset(0f, y), Size(size.width, (size.height - 2 * y).coerceAtLeast(0f)),
            CornerRadius(10.dp.toPx()))
    }
    StudioSelectionStrip(labels.size, selected, track, spacing = 4.dp, recoil = 1.75.dp, frame = frame,
        indicator = { rect ->
            val line = if (enabled && !native) 1.dp.toPx() else 0f
            val bounds = studioChoiceFillBounds(rect, line)
            if (native) {
                drawRoundRect(fill, bounds.topLeft, bounds.size, CornerRadius(15.dp.toPx()))
            } else {
                val outline = shape.createOutline(bounds.size, layoutDirection, this)
                translate(bounds.left, bounds.top) {
                    drawOutline(outline, fill)
                    if (line > 0f) drawOutline(outline, visual.segmentBorder, style = Stroke(line))
                }
            }
        },
    ) { i, placement ->
        val active = selected == i
        val ink = if (frame != null) {
            if (active) visual.onSegment else colors.onSurface
        } else animateColorAsState(when {
            !enabled -> colors.onSurface.copy(alpha = .38f)
            active -> visual.onSegment
            else -> colors.onSurfaceVariant
        }, tween(150), label = "option ink").value
        Box(placement.studioControl(shape, active, enabled, role) { choose(i) }
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 15.dp, vertical = 11.dp),
            contentAlignment = Alignment.Center) {
            val artwork = if (frame == null) Modifier else Modifier.studioChoiceMotionInk(
                frame, shape, active, visual.onSegment, colors.onSurface,
            )
            Text(labels[i], modifier = artwork, style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1)
        }
    }
}

@Composable
internal fun <T : Any> StudioListDetail(wide: Boolean, listWidth: Dp, selected: T?, label: String,
    keyOf: (T) -> Any = { it }, list: @Composable () -> Unit, detail: @Composable (T) -> Unit) {
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (wide) Box(Modifier.width(listWidth).fillMaxHeight().studioGlass(StudioGlassRole.Panel)
            .padding(horizontal = 6.dp, vertical = 4.dp)) { list() }
        StudioSwitch(selected, label, Modifier.weight(1f).fillMaxHeight(), layered = !wide,
            keyOf = { it?.let(keyOf) }, order = { if (it == null) 0 else 1 }) { entry ->
            if (entry != null) {
                val surface = if (wide) Modifier.studioGlass(StudioGlassRole.Panel).padding(horizontal = 6.dp)
                    else Modifier.background(MaterialTheme.colorScheme.surface)
                Box(Modifier.fillMaxSize().then(surface)) { detail(entry) }
            } else if (!wide) list()
        }
    }
}
