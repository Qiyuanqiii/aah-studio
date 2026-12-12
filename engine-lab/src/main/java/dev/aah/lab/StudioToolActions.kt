package dev.aah.lab

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun StudioToolRow(content: @Composable () -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) { content() }
}

@Composable
internal fun StudioToolAction(
    symbol: StudioSymbol, label: String, enabled: Boolean = true, action: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .98f else 1f, spring(stiffness = 750f), label = "tool press")
    TextButton(
        onClick = action, enabled = enabled, interactionSource = source,
        modifier = Modifier.graphicsLayer { scaleX = scale; scaleY = scale },
        shape = MaterialTheme.shapes.small,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        colors = ButtonDefaults.textButtonColors(
            contentColor = colors.primary,
        ),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StudioMark(symbol, Modifier.size(17.dp))
            Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

internal data class StudioProjectAction(
    val symbol: StudioSymbol, val label: String, val enabled: Boolean, val startsGroup: Boolean = false,
    val run: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StudioResourcesButton(actions: List<StudioProjectAction>, enabled: Boolean, beforeOpen: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        StudioIconButton(StudioSymbol.Plus, "添加资源", enabled = enabled, onClick = {
            beforeOpen()
            expanded = true
        })
        if (LocalConfiguration.current.screenWidthDp < 600) {
            if (expanded && enabled) {
                val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                val scope = rememberCoroutineScope()
                var closing by remember { mutableStateOf(false) }
                ModalBottomSheet(onDismissRequest = { expanded = false }, sheetState = sheet,
                    containerColor = MaterialTheme.colorScheme.surface) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(start = 12.dp, end = 12.dp, bottom = 16.dp)) {
                        ResourceActions(actions) { action ->
                            if (!closing) {
                                closing = true
                                scope.launch {
                                    try {
                                        sheet.hide()
                                        expanded = false
                                        action.run()
                                    } finally { closing = false }
                                }
                            }
                        }
                    }
                }
            }
        } else DropdownMenu(
            expanded && enabled, onDismissRequest = { expanded = false },
            shape = MaterialTheme.shapes.large,
            containerColor = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            ResourceActions(actions) { action ->
                expanded = false
                action.run()
            }
        }
    }
}

@Composable
private fun ResourceActions(actions: List<StudioProjectAction>, choose: (StudioProjectAction) -> Unit) {
    actions.forEachIndexed { index, action ->
        if (index > 0 && action.startsGroup) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        DropdownMenuItem(
            text = { Text(action.label) },
            leadingIcon = { StudioMark(action.symbol, Modifier.size(18.dp)) },
            modifier = Modifier.padding(horizontal = 4.dp).clip(MaterialTheme.shapes.medium),
            enabled = action.enabled, onClick = { choose(action) },
        )
    }
}

@Composable
internal fun StudioAttachmentChip(
    name: String, symbol: StudioSymbol, enabled: Boolean, remove: () -> Unit, open: (() -> Unit)? = null,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(Modifier.widthIn(max = 270.dp).padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            StudioMark(symbol, Modifier.size(16.dp))
            if (open == null) {
                Text(name, Modifier.weight(1f, fill = false).padding(start = 8.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
            } else {
                TextButton(onClick = open, enabled = enabled, modifier = Modifier.weight(1f, fill = false),
                    contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                }
            }
            IconButton(onClick = remove, enabled = enabled) {
                StudioMark(StudioSymbol.Close, Modifier.size(15.dp), description = "移除 $name")
            }
        }
    }
}
