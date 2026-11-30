package dev.aah.lab

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat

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
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onRequestDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val floating = maxWidth >= 720.dp && maxHeight >= 620.dp
            val colors = MaterialTheme.colorScheme
            val view = LocalView.current
            val window = (view.parent as? DialogWindowProvider)?.window
            val darkSystemIcons = !floating && !isSystemInDarkTheme()
            SideEffect {
                if (window != null) {
                    WindowCompat.getInsetsController(window, view).apply {
                        isAppearanceLightStatusBars = darkSystemIcons
                        isAppearanceLightNavigationBars = darkSystemIcons
                    }
                }
            }
            Box(
                Modifier.fillMaxSize().then(if (floating) Modifier else Modifier.background(colors.surface))
                    .safeDrawingPadding().imePadding().then(if (floating) Modifier.padding(24.dp) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    Modifier.then(if (floating) Modifier.sizeIn(maxWidth = 840.dp, maxHeight = 820.dp) else Modifier)
                        .fillMaxSize(),
                    shape = if (floating) RoundedCornerShape(24.dp) else RoundedCornerShape(0.dp),
                    color = colors.surface,
                ) {
                    Column {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 12.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (onBack != null) {
                                IconButton(onClick = onBack, enabled = backEnabled) {
                                    StudioMark(StudioSymbol.Back, Modifier.size(20.dp), description = "返回")
                                }
                            } else {
                                StudioMark(symbol, Modifier.padding(start = 8.dp).size(22.dp), colors.primary)
                            }
                            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                            IconButton(onClick = onDismiss, enabled = dismissEnabled) {
                                StudioMark(StudioSymbol.Close, Modifier.size(20.dp), description = "关闭")
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(2.dp), contentAlignment = Alignment.BottomCenter) {
                            HorizontalDivider(color = colors.outlineVariant)
                            ToolBusyIndicator(busy)
                        }
                        Column(
                            Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (floating) 24.dp else 16.dp),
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
) {
    val colors = MaterialTheme.colorScheme
    val background = if (selected == null) Color.Transparent else {
        animateColorAsState(
            if (selected) colors.secondaryContainer else Color.Transparent,
            label = "File row selection",
        ).value
    }
    val action = when {
        onClick == null -> Modifier
        selected == null -> Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        else -> Modifier.selectable(selected = selected, enabled = enabled, role = Role.Button, onClick = onClick)
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(9.dp),
        color = background,
        contentColor = if (selected == true) colors.onSecondaryContainer else colors.onSurface,
    ) {
        Row(
            action.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StudioMark(symbol, Modifier.size(19.dp), if (enabled) colors.primary else colors.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (supporting != null) {
                    Text(supporting, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            if (onClick != null) StudioMark(StudioSymbol.Chevron, Modifier.size(16.dp), colors.onSurfaceVariant)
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
        shape = RoundedCornerShape(10.dp),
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
        shape = RoundedCornerShape(10.dp),
    ) {
        SelectionContainer(Modifier.padding(12.dp)) {
            Text(value, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
        }
    }
}
