package dev.aah.lab

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
private fun Modifier.studioChoiceSurface(
    selected: Boolean, enabled: Boolean, warning: Boolean = false, compact: Boolean = false,
): Modifier {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val shape = studioSelectionShape()
    val background by animateColorAsState(
        when {
            !selected -> Color.Transparent
            warning -> colors.errorContainer
            !enabled -> colors.onSurface.copy(alpha = .10f)
            else -> visual.selection
        },
        label = "Choice background",
    )
    return then(if (compact) Modifier else Modifier.fillMaxWidth())
        .sizeIn(minWidth = 48.dp, minHeight = 48.dp).background(background, shape)
        .studioSelectionEdge(selected && enabled && !warning, shape)
}

@Composable
internal fun Modifier.studioToggleRow(value: Boolean, enabled: Boolean, role: Role, onValueChange: (Boolean) -> Unit): Modifier {
    val interactions = remember { MutableInteractionSource() }
    val shape = studioSelectionShape()
    return studioChoiceSurface(value, enabled).clip(shape).studioFocusRing(interactions, shape, enabled)
        .toggleable(value, interactionSource = interactions, indication = ripple(),
            enabled = enabled, role = role, onValueChange = onValueChange)
        .studioPressScale(interactions, enabled, pressedScale = .985f)
}

@Composable
internal fun StudioChoiceRow(
    label: String,
    supporting: String?,
    selected: Boolean,
    enabled: Boolean = true,
    warning: Boolean = false,
    compact: Boolean = false,
    onSelect: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val accent = if (warning) colors.error else colors.primary
    val ink by animateColorAsState(when {
        warning -> colors.error
        !enabled -> colors.onSurfaceVariant
        selected -> LocalStudioVisuals.current.onSelection
        compact -> colors.onSurfaceVariant
        else -> colors.onSurface
    }, label = "Choice text")
    Row(
        Modifier.studioChoiceSurface(selected, enabled, warning, compact)
            .studioControl(studioSelectionShape(), selected, enabled, Role.RadioButton,
                pressedScale = if (compact) .96f else .985f, focusColor = accent, onClick = onSelect)
            .padding(horizontal = if (compact) 9.dp else 12.dp, vertical = if (compact) 6.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The row is the only focusable action, even when the label wraps.
        RadioButton(selected, onClick = null, enabled = enabled,
            colors = RadioButtonDefaults.colors(selectedColor = accent))
        if (compact && supporting == null) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = ink)
        } else Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium, color = ink)
            if (supporting != null) Text(supporting, style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant)
        }
    }
}
