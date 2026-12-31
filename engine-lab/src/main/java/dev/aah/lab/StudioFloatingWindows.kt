package dev.aah.lab

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp

@Composable
private fun studioDialogShape() = if (LocalStudioVisuals.current.mode == StudioThemeMode.SKETCHBOOK)
    MaterialTheme.shapes.extraLarge else StudioGlassRole.Dialog.shape

/** Keep the dialog's opaque backing even when the invoking control has a translucent tint. */
@Composable
internal fun StudioDialogSurface(
    modifier: Modifier,
    floating: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = if (floating) studioDialogShape() else RectangleShape
    Surface(
        modifier = if (floating) modifier.studioInkFrame(shape)
            .studioGlass(StudioGlassRole.Dialog, shape, clip = false) else modifier,
        shape = shape,
        color = if (floating) Color.Transparent else colors.surface,
        contentColor = colors.onSurface,
        content = content,
    )
}

/** Material still owns window focus, button wrapping, dismissal and accessibility. */
@Composable
internal fun StudioAlertDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
) {
    val shape = studioDialogShape()
    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = Modifier.studioInkFrame(shape).studioGlass(StudioGlassRole.Dialog, shape, clip = false),
        shape = shape,
        containerColor = Color.Transparent,
        title = { ProvideTextStyle(MaterialTheme.typography.titleLarge, title) },
        text = text,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
        icon = icon,
    )
}

@Composable
internal fun StudioDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val visual = LocalStudioVisuals.current
    val shape = if (visual.useGlass) StudioGlassRole.Menu.shape else MaterialTheme.shapes.medium
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        // The popup surface clips the scrolling column. Keep the shadow on the outside.
        modifier = modifier.studioGlass(StudioGlassRole.Menu, shape, elevated = false, clip = false),
        shape = shape,
        containerColor = Color.Transparent,
        shadowElevation = if (visual.useGlass) StudioGlassRole.Menu.elevation.dp else 0.dp,
        offset = DpOffset(0.dp, 6.dp),
        content = content,
    )
}

@Composable
internal fun StudioMenuItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    symbol: StudioSymbol? = null,
    enabled: Boolean = true,
    checked: Boolean = false,
) {
    val visual = LocalStudioVisuals.current
    val shape = MaterialTheme.shapes.small
    val interactions = remember { MutableInteractionSource() }
    DropdownMenuItem(
        modifier = modifier.padding(horizontal = 4.dp).heightIn(min = 48.dp)
            .clip(shape).background(if (checked) visual.selection else Color.Transparent)
            .studioSelectionEdge(checked, shape).studioFocusRing(interactions, shape, enabled)
            .semantics { if (checked) selected = true },
        text = text,
        leadingIcon = if (symbol != null) ({ StudioMark(symbol, Modifier.size(20.dp)) }) else null,
        trailingIcon = if (checked) ({ StudioMark(StudioSymbol.Check, Modifier.size(18.dp)) }) else null,
        colors = if (checked) MenuDefaults.itemColors(
            textColor = visual.onSelection, leadingIconColor = visual.onSelection, trailingIconColor = visual.onSelection,
        ) else MenuDefaults.itemColors(),
        contentPadding = PaddingValues(horizontal = 12.dp),
        interactionSource = interactions,
        enabled = enabled,
        onClick = onClick,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StudioActionSheet(
    onDismissRequest: () -> Unit,
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        modifier = Modifier.padding(horizontal = 8.dp),
        sheetMaxWidth = 520.dp,
        shape = studioDialogShape(),
        containerColor = if (LocalStudioVisuals.current.useGlass) colors.surfaceContainerLow else colors.surface,
        contentColor = colors.onSurface,
        dragHandle = { BottomSheetDefaults.DragHandle(height = 4.dp, color = colors.onSurfaceVariant) },
    ) {
        // Material offsets the sheet *after* its modifier. Paint inside so the rim follows
        // swipes and predictive back, and let the standard handle keep its dismiss action.
        Column(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp)
                .studioGlass(StudioGlassRole.Menu, elevated = false),
            content = content,
        )
    }
}
