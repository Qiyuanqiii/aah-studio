package dev.aah.lab

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

internal data class StudioToolFrame(val wide: Boolean, val short: Boolean, val margin: Dp) {
    val floating get() = margin > 0.dp
    // Keep the phone's 16dp text inset and content breakpoints as the window lifts off the edge.
    val inset get() = if (wide) 24.dp else 16.dp - margin
    val verticalMargin get() = if (wide && short) 6.dp else margin
}

internal fun studioToolFrame(width: Dp, height: Dp, availableHeight: Dp, fullScreen: Boolean): StudioToolFrame {
    val wide = !fullScreen && width >= 720.dp && height >= 620.dp
    val short = availableHeight < 340.dp
    val margin = when {
        wide -> 24.dp
        fullScreen || short || width < 320.dp -> 0.dp
        else -> 8.dp
    }
    return StudioToolFrame(wide, short, margin)
}

@Composable
internal fun ToolDialogFrame(
    title: String,
    symbol: StudioSymbol,
    onDismiss: () -> Unit,
    busy: Boolean = false,
    dismissEnabled: Boolean = true,
    onBack: (() -> Unit)? = null,
    backEnabled: Boolean = true,
    onRequestDismiss: () -> Unit = onDismiss,
    fullScreen: Boolean = false,
    navigationBackLabel: String = stringResource(R.string.studio_back),
    dismissLabel: String = stringResource(R.string.studio_close),
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onRequestDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val density = LocalDensity.current
            val available = maxHeight - with(density) { WindowInsets.ime.getBottom(this).toDp() }
            val frame = studioToolFrame(maxWidth, maxHeight, available, fullScreen)
            val showSymbol = frame.floating && !frame.short && maxWidth >= 380.dp * density.fontScale
            val colors = MaterialTheme.colorScheme
            val view = LocalView.current
            val window = (view.parent as? DialogWindowProvider)?.window
            StudioSystemBars(window, frame.floating)
            Box(
                Modifier.fillMaxSize().then(if (frame.floating) Modifier else Modifier.background(colors.surface))
                    .safeDrawingPadding().padding(horizontal = frame.margin, vertical = frame.verticalMargin),
                contentAlignment = Alignment.Center,
            ) {
                StudioDialogSurface(
                    Modifier.then(if (frame.wide) Modifier.sizeIn(maxWidth = 840.dp, maxHeight = 820.dp) else Modifier)
                        .fillMaxSize(),
                    floating = frame.floating,
                ) {
                    Column {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = if (frame.short) 48.dp else 60.dp)
                                .padding(horizontal = if (frame.wide) 18.dp else 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (onBack != null) {
                                StudioIconButton(StudioSymbol.Back, navigationBackLabel, onClick = onBack, enabled = backEnabled)
                            } else if (showSymbol) {
                                StudioIconTile(symbol, size = 36.dp, accented = true)
                            }
                            val titleInset = if (!frame.floating && onBack == null) 8.dp else 0.dp
                            Text(title, Modifier.weight(1f).padding(start = titleInset).semantics { heading() },
                                style = if (frame.short) MaterialTheme.typography.titleMedium
                                    else MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp, lineHeight = 26.sp),
                                maxLines = if (frame.short) 1 else 2, overflow = TextOverflow.Ellipsis)
                            StudioIconButton(StudioSymbol.Close, dismissLabel,
                                fill = colors.surfaceContainerLow, rim = colors.outlineVariant,
                                onClick = onDismiss, enabled = dismissEnabled)
                        }
                        Box(Modifier.fillMaxWidth().padding(horizontal = frame.inset).height(2.dp), contentAlignment = Alignment.BottomCenter) {
                            HorizontalDivider(color = colors.outlineVariant)
                            ToolBusyIndicator(busy)
                        }
                        Column(
                            Modifier.weight(1f).fillMaxWidth().padding(horizontal = frame.inset)
                                .padding(bottom = if (frame.floating && !frame.wide) 8.dp else 0.dp),
                            content = content,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolBusyIndicator(busy: Boolean) {
    AnimatedVisibility(busy, enter = fadeIn(), exit = fadeOut()) {
        LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
    }
}

@Composable
internal fun ToolRow(
    label: String,
    symbol: StudioSymbol,
    onClick: (() -> Unit)?,
    supporting: String? = null,
    enabled: Boolean = true,
    selected: Boolean? = null,
    selectionRole: Role = Role.Button,
) {
    val colors = MaterialTheme.colorScheme
    val shape = if (selected == null) MaterialTheme.shapes.medium else studioSelectionShape()
    val visual = LocalStudioVisuals.current
    val interactions = remember { MutableInteractionSource() }
    val background = if (selected == null) Color.Transparent else {
        animateColorAsState(
            if (selected) visual.selection else Color.Transparent,
            tween(155),
            label = "tool row selection",
        ).value
    }
    val muted = when {
        !enabled -> colors.onSurface.copy(alpha = .68f)
        selected == true -> visual.onSelection.copy(alpha = .86f)
        else -> colors.onSurfaceVariant
    }
    val action = when {
        onClick == null -> Modifier
        selected == null -> Modifier.clickable(enabled = enabled, role = Role.Button,
            interactionSource = interactions, indication = ripple(), onClick = onClick)
        else -> Modifier.selectable(selected = selected, enabled = enabled, role = selectionRole,
            interactionSource = interactions, indication = ripple(), onClick = onClick)
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = background,
        contentColor = when {
            !enabled -> muted
            selected == true -> visual.onSelection
            else -> colors.onSurface
        },
    ) {
        Row(
            Modifier.studioSelectionEdge(selected == true, shape)
                .studioFocusRing(interactions, shape, enabled && onClick != null)
                .then(action).heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StudioIconTile(symbol, accented = selected == true, enabled = enabled)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (supporting != null) {
                    Text(supporting, style = MaterialTheme.typography.bodySmall, color = muted)
                }
            }
            if (onClick != null) {
                val mark = Modifier.size(18.dp).studioPressScale(interactions, enabled, pressedScale = .88f)
                if (selected == null) {
                    StudioMark(StudioSymbol.Chevron, mark, if (enabled) muted else colors.onSurface.copy(alpha = .38f))
                } else {
                    Crossfade(selected, mark, animationSpec = tween(155), label = "tool row mark") { checked ->
                        StudioMark(if (checked) StudioSymbol.Check else StudioSymbol.Chevron, Modifier.fillMaxSize(),
                            if (checked && enabled) visual.onSelection else muted)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ToolButtonLabel(symbol: StudioSymbol, label: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        StudioMark(symbol, Modifier.size(16.dp))
        Text(label)
    }
}

@Composable
internal fun ToolNotice(message: String, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().then(if (error) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
        color = if (error) colors.errorContainer else colors.surfaceContainerLow,
        contentColor = if (error) colors.onErrorContainer else colors.onSurfaceVariant,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StudioMark(if (error) StudioSymbol.Warning else StudioSymbol.Shield, Modifier.size(18.dp))
            SelectionContainer(Modifier.weight(1f)) {
                Text(message, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun ToolCodeBlock(value: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
    ) {
        SelectionContainer(Modifier.padding(12.dp)) {
            Text(value, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
        }
    }
}
