package dev.aah.lab

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun StudioToolRow(content: @Composable () -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) { content() }
}

@Composable
internal fun StudioToolAction(
    symbol: StudioSymbol, label: String, enabled: Boolean = true, modifier: Modifier = Modifier, action: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val source = remember { MutableInteractionSource() }
    val shape = MaterialTheme.shapes.small
    TextButton(
        onClick = action, enabled = enabled, interactionSource = source,
        modifier = modifier.heightIn(min = 48.dp).studioFocusRing(source, shape, enabled),
        shape = shape,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        colors = ButtonDefaults.textButtonColors(
            contentColor = colors.primary,
        ),
    ) {
        Row(Modifier.studioPressScale(source, enabled),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StudioMark(symbol, Modifier.size(17.dp))
            Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

internal data class StudioProjectAction(
    val symbol: StudioSymbol,
    val label: String,
    val enabled: Boolean = true,
    val selected: Boolean = false,
    val startsGroup: Boolean = false,
    val run: () -> Unit,
)

@Composable
internal fun Modifier.studioMenuState(expanded: Boolean): Modifier {
    val description = stringResource(if (expanded) R.string.studio_home_expanded else R.string.studio_home_collapsed)
    return semantics { stateDescription = description }
}

// A sheet can take several frames to close. Never dispatch a removed, disabled, or ambiguous choice.
internal fun List<StudioProjectAction>.currentMenuAction(choice: StudioProjectAction): (() -> Unit)? =
    singleOrNull { it.symbol == choice.symbol && it.label == choice.label }
        ?.takeIf { it.enabled && choice.enabled }?.run

/** An anchored menu on the desk, a reachable action sheet on the phone. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StudioActionMenu(
    actions: List<StudioProjectAction>,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    anchor: @Composable (state: Modifier, open: () -> Unit) -> Unit,
) {
    // A menu belongs to its active page. Re-enabling the anchor must not reopen an old choice.
    val available = enabled && LocalStudioActive.current && actions.isNotEmpty()
    val currentActions by rememberUpdatedState(if (available) actions else emptyList())
    var visible by remember(available) { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val colors = MaterialTheme.colorScheme
    Box(modifier) {
        anchor(Modifier.studioMenuState(visible && available)) {
            if (available && !visible) {
                focus.clearFocus()
                keyboard?.hide()
                visible = true
            }
        }
        val screen = LocalConfiguration.current
        if (screen.screenWidthDp < 600 || screen.screenHeightDp < 440) {
            if (visible && available) {
                val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                val scope = rememberCoroutineScope()
                var closing by remember { mutableStateOf(false) }
                ModalBottomSheet(onDismissRequest = { visible = false }, sheetState = sheet,
                    containerColor = colors.surface) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(start = 12.dp, end = 12.dp, bottom = 16.dp)) {
                        StudioMenuItems(actions) { action ->
                            if (visible && !closing && action.enabled) {
                                closing = true
                                scope.launch {
                                    try {
                                        sheet.hide()
                                        if (visible && !sheet.isVisible) {
                                            visible = false
                                            currentActions.currentMenuAction(action)?.invoke()
                                        }
                                    } finally { closing = false }
                                }
                            }
                        }
                    }
                }
            }
        } else DropdownMenu(
            expanded = visible && available, onDismissRequest = { visible = false },
            modifier = Modifier.widthIn(min = 212.dp, max = 328.dp),
            shape = MaterialTheme.shapes.large, containerColor = colors.surface,
            border = BorderStroke(1.dp, colors.outlineVariant),
        ) {
            StudioMenuItems(actions) { action ->
                if (available && visible && action.enabled) {
                    visible = false
                    currentActions.currentMenuAction(action)?.invoke()
                }
            }
        }
    }
}

@Composable
internal fun StudioMenuItems(actions: List<StudioProjectAction>, choose: (StudioProjectAction) -> Unit) {
    val colors = MaterialTheme.colorScheme
    actions.forEachIndexed { index, action ->
        if (index > 0 && action.startsGroup) HorizontalDivider(Modifier.padding(vertical = 5.dp), color = colors.outlineVariant)
        DropdownMenuItem(
            text = { Text(action.label, maxLines = 2, overflow = TextOverflow.MiddleEllipsis) },
            leadingIcon = { StudioMark(action.symbol, Modifier.size(20.dp)) },
            trailingIcon = if (action.selected) {
                { StudioMark(StudioSymbol.Check, Modifier.size(18.dp), colors.primary) }
            } else null,
            modifier = Modifier.padding(horizontal = 4.dp).heightIn(min = 52.dp)
                .clip(MaterialTheme.shapes.medium).semantics { if (action.selected) selected = true },
            enabled = action.enabled, onClick = { choose(action) },
        )
    }
}

@Composable
internal fun StudioTarget(
    name: String, actions: List<StudioProjectAction>, enabled: Boolean, modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val inactive = colors.onSurface.copy(alpha = .38f)
    val description = stringResource(R.string.studio_home_target_description, name)
    StudioActionMenu(actions, enabled, modifier) { state, open ->
        Row(state.heightIn(min = 48.dp)
            .studioControl(MaterialTheme.shapes.medium, enabled = enabled, onClick = open)
            .semantics { contentDescription = description }
            .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            StudioMark(StudioSymbol.Folder, Modifier.size(20.dp), if (enabled) colors.primary else inactive)
            Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium,
                color = if (enabled) colors.onSurface else inactive, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            StudioMark(StudioSymbol.Down, Modifier.size(14.dp), if (enabled) colors.onSurfaceVariant else inactive)
        }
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
                    maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.labelMedium)
            } else {
                TextButton(onClick = open, enabled = enabled, modifier = Modifier.weight(1f, fill = false),
                    contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.labelMedium)
                }
            }
            IconButton(onClick = remove, enabled = enabled) {
                StudioMark(StudioSymbol.Close, Modifier.size(15.dp), description = stringResource(R.string.studio_home_remove_item, name))
            }
        }
    }
}
