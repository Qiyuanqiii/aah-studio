package dev.aah.lab

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * Main actions use their own fill, not the link/focus colour. In Universal Code's
 * light theme the action is white while its label and ordinary links are charcoal.
 * Keep Material's input handling, disabled state and original native defaults.
 */
@Composable
internal fun StudioButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape? = null,
    destructive: Boolean = false,
    disabledContentColor: Color = Color.Unspecified,
    content: @Composable RowScope.() -> Unit,
) {
    val visual = LocalStudioVisuals.current
    val native = visual.mode == StudioThemeMode.NATIVE
    val outline = shape ?: if (native) ButtonDefaults.shape else MaterialTheme.shapes.small
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val fill = when {
        destructive -> visual.dangerAction
        native -> MaterialTheme.colorScheme.primary
        pressed -> visual.actionPressed
        else -> visual.action
    }
    val ink = if (destructive) visual.onDangerAction else visual.onAction
    Button(
        onClick = onClick,
        modifier = if (enabled && !native) modifier.studioInkFrame(outline) else modifier,
        enabled = enabled,
        shape = outline,
        colors = ButtonDefaults.buttonColors(
            containerColor = fill, contentColor = ink, disabledContentColor = disabledContentColor,
        ),
        border = if (enabled && !native && !destructive) BorderStroke(1.dp, visual.actionBorder) else null,
        interactionSource = interactions,
        content = content,
    )
}
