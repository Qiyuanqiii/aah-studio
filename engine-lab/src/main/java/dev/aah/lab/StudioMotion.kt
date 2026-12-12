package dev.aah.lab

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal val StudioEase = CubicBezierEasing(.2f, 0f, 0f, 1f)
internal val LocalStudioActive = compositionLocalOf { true }

// Keep outgoing content for drawing only. Never dispatch touches or accessibility actions to it.
internal fun Modifier.studioActive(active: Boolean) = if (active) this else
    clearAndSetSemantics { hideFromAccessibility() }.pointerInput(Unit) {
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

@Composable
internal fun StudioDisclosure(expanded: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        expanded,
        enter = expandVertically(tween(210, easing = StudioEase), expandFrom = Alignment.Top) + fadeIn(tween(160)),
        exit = shrinkVertically(tween(165), shrinkTowards = Alignment.Top) + fadeOut(tween(105)),
    ) { content() }
}

/** Measure the actual labels so the moving selection also fits long dates and larger system fonts. */
@Composable
internal fun StudioChoices(labels: List<String>, selected: Int, choose: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val bounds = remember(labels) { mutableStateMapOf<Int, Rect>() }
    val highlight = bounds[selected]?.let {
        animateRectAsState(it, spring(dampingRatio = 1f, stiffness = 650f), label = "selected option")
    }
    Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup().drawBehind {
        highlight?.value?.let { rect ->
            drawRoundRect(colors.primaryContainer, rect.topLeft, rect.size, CornerRadius(15.dp.toPx()))
        }
    }, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        labels.forEachIndexed { i, label ->
            val selectedHere = selected == i
            val ink by animateColorAsState(if (selectedHere) colors.onPrimaryContainer else colors.onSurfaceVariant,
                tween(160), label = "option ink")
            val reveal = remember { BringIntoViewRequester() }
            LaunchedEffect(selectedHere) { if (selectedHere) reveal.bringIntoView() }
            Box(Modifier.padding(vertical = 5.dp).onPlaced { bounds[i] = it.boundsInParent() }
                .clip(RoundedCornerShape(15.dp)).bringIntoViewRequester(reveal)
                .selectable(selectedHere, role = Role.Tab, onClick = { choose(i) })
                .heightIn(min = 38.dp).padding(horizontal = 15.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1)
            }
        }
    }
}

@Composable
internal fun <T : Any> StudioListDetail(wide: Boolean, listWidth: Dp, selected: T?, label: String,
    keyOf: (T) -> Any = { it }, list: @Composable () -> Unit, detail: @Composable (T) -> Unit) {
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        if (wide) Box(Modifier.width(listWidth).fillMaxHeight()) { list() }
        StudioSwitch(selected, label, Modifier.weight(1f).fillMaxHeight(), layered = !wide,
            keyOf = { it?.let(keyOf) }, order = { if (it == null) 0 else 1 }) { entry ->
            if (entry != null) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { detail(entry) }
            } else if (!wide) list()
        }
    }
}
