package dev.aah.lab

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioStartHeading(mode: TaskMode, project: ProjectSession, compact: Boolean, wide: Boolean) {
    val inProject = mode == TaskMode.PROJECT && project.uri != null
    val visual = LocalStudioVisuals.current
    val creating = mode == TaskMode.NEW_PROJECT
    val title = when {
        inProject -> project.name.ifBlank { stringResource(R.string.studio_home_current_project) }
        creating -> stringResource(R.string.studio_home_new_android)
        else -> "AAH Studio"
    }
    val sketch = visual.mode == StudioThemeMode.SKETCHBOOK && !visual.highContrast
    val titleStyle = when {
        compact -> MaterialTheme.typography.titleLarge
        wide -> MaterialTheme.typography.headlineLarge
        else -> MaterialTheme.typography.headlineMedium
    }
    val halo = if (visual.useGlass) Shadow(
        color = visual.colors.background.copy(alpha = .85f), blurRadius = with(LocalDensity.current) { 10.dp.toPx() },
    ) else null
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (sketch && !compact) {
            StudioSketchCover()
            Spacer(Modifier.height(12.dp))
        }
        Row(
            Modifier.studioPhotoBacking(12.dp, 6.dp, maxPhotoAlpha = .25f).padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!sketch && !compact) DeskBrandMark(if (wide) 38.dp else 32.dp)
            Text(title, Modifier.weight(1f, fill = false)
                .then(if (inProject || creating) Modifier else Modifier.studioInkTitle()).semantics { heading() },
                style = titleStyle.copy(shadow = halo),
                color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.MiddleEllipsis,
                textAlign = TextAlign.Center)
        }
    }
}

@Composable
internal fun StudioStartActions(
    mode: TaskMode, project: ProjectSession, enabled: Boolean,
    onCreate: () -> Unit, onOpen: () -> Unit, onFiles: () -> Unit, onBuild: () -> Unit, onWorkspace: () -> Unit,
) {
    val inProject = mode == TaskMode.PROJECT && project.uri != null
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (mode == TaskMode.NEW_PROJECT) {
            StartAction(StudioSymbol.Workspace, project.workspaceName.ifBlank { stringResource(R.string.studio_home_choose_workspace) },
                enabled, onWorkspace, Modifier.widthIn(max = 300.dp), accented = false)
        } else {
            val size = LocalDensity.current.fontScale.coerceIn(1f, 1.45f)
            ProjectActionPair(Modifier.widthIn(max = 336.dp * size), iconAndPadding = 20.dp + 20.dp + 8.dp) { button ->
                if (inProject) {
                    StartAction(StudioSymbol.Files, stringResource(R.string.studio_home_project_files), enabled, onFiles, button, true)
                    StartAction(StudioSymbol.Build, stringResource(R.string.studio_home_build_apk), enabled, onBuild, button, false)
                } else {
                    StartAction(StudioSymbol.Plus, stringResource(R.string.studio_home_new_project), enabled, onCreate, button, true)
                    StartAction(StudioSymbol.FolderOpen, stringResource(R.string.studio_home_open_project), enabled, onOpen, button, false)
                }
            }
        }
    }
}

@Composable
private fun StartAction(
    icon: StudioSymbol, title: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier, accented: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val visual = LocalStudioVisuals.current
    val primaryAction = accented && enabled
    val shape = if (visual.mode == StudioThemeMode.SKETCHBOOK) MaterialTheme.shapes.medium else RoundedCornerShape(16.dp)
    val interactions = remember { MutableInteractionSource() }
    Surface(
        onClick = onClick, enabled = enabled, interactionSource = interactions,
        modifier = modifier.then(if (enabled) Modifier.studioInkFrame(shape) else Modifier)
            .studioFocusRing(interactions, shape, enabled)
            .studioGlass(StudioGlassRole.Toolbar, shape, elevated = false)
            .semantics { role = Role.Button },
        shape = shape,
        color = Color.Transparent,
        contentColor = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = .38f),
    ) {
        Row(Modifier.heightIn(min = 48.dp).studioPressScale(interactions, enabled).padding(horizontal = 10.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            StudioMark(icon, Modifier.size(20.dp), if (primaryAction) colors.primary else LocalContentColor.current)
            Text(title, style = MaterialTheme.typography.labelLarge,
                fontWeight = if (primaryAction) FontWeight.SemiBold else null, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun StudioEmptyState(symbol: StudioSymbol, title: String, action: String, onAction: () -> Unit, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val illustrated = maxHeight >= 208.dp
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (illustrated) {
                Box(Modifier.size(92.dp, 80.dp), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.matchParentSize()) {
                        val accent = colors.primary
                        val side = 58.dp.toPx()
                        val origin = center - Offset(side / 2, side / 2)
                        val radius = CornerRadius(16.dp.toPx())
                        rotate(-13f) {
                            drawRoundRect(accent.copy(alpha = .19f), origin - Offset(5.dp.toPx(), 2.dp.toPx()),
                                Size(side, side), radius)
                        }
                        drawRoundRect(colors.surface, origin - Offset(2.dp.toPx(), 2.dp.toPx()),
                            Size(side + 4.dp.toPx(), side + 4.dp.toPx()), CornerRadius(18.dp.toPx()))
                        drawRoundRect(Brush.linearGradient(listOf(accent.copy(alpha = .65f), accent),
                            origin, origin + Offset(side, side)), origin, Size(side, side), radius)
                    }
                    StudioMark(symbol, Modifier.size(30.dp), colors.onPrimary)
                }
                Spacer(Modifier.height(8.dp))
            }
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                color = colors.onSurface, textAlign = TextAlign.Center)
            Spacer(Modifier.height(18.dp))
            StudioButton(onClick = onAction, enabled = enabled, shape = MaterialTheme.shapes.medium, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(action)
            }
        }
    }
}
