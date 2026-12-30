package dev.aah.lab

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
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
internal fun StudioStart(
    mode: TaskMode, project: ProjectSession, enabled: Boolean, compact: Boolean, wide: Boolean,
    onCreate: () -> Unit, onOpen: () -> Unit, onFiles: () -> Unit, onBuild: () -> Unit, onWorkspace: () -> Unit,
) {
    val inProject = mode == TaskMode.PROJECT && project.uri != null
    val visual = LocalStudioVisuals.current
    val creating = mode == TaskMode.NEW_PROJECT
    val title = when {
        inProject -> project.name.ifBlank { stringResource(R.string.studio_home_current_project) }
        creating -> stringResource(R.string.studio_home_new_android)
        else -> "AAH Studio"
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (!compact) {
            if (visual.mode == StudioThemeMode.SKETCHBOOK && !visual.highContrast) StudioSketchCover()
            else StudioIllustration()
            Spacer(Modifier.height(12.dp))
        }
        Text(title, Modifier.studioPhotoBacking(12.dp, 2.dp, maxPhotoAlpha = .55f).padding(horizontal = 12.dp)
            .then(if (inProject || creating) Modifier else Modifier.studioInkTitle()).semantics { heading() },
            style = if (wide) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.MiddleEllipsis,
            textAlign = TextAlign.Center)
        Spacer(Modifier.height(if (compact) 12.dp else 24.dp))
        if (creating) {
            StartAction(StudioSymbol.Workspace, project.workspaceName.ifBlank { stringResource(R.string.studio_home_choose_workspace) },
                enabled, onWorkspace, Modifier.widthIn(max = 300.dp), accented = false)
        } else {
            val size = LocalDensity.current.fontScale.coerceIn(1f, 1.45f)
            ProjectActionPair(Modifier.widthIn(max = 306.dp * size), iconAndPadding = 20.dp + 20.dp + 8.dp) { button ->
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
    val primaryAction = accented && enabled && visual.mode != StudioThemeMode.NATIVE
    val shape = MaterialTheme.shapes.medium
    val interactions = remember { MutableInteractionSource() }
    Surface(
        onClick = onClick, enabled = enabled, interactionSource = interactions,
        modifier = modifier.then(if (enabled) Modifier.studioInkFrame(shape) else Modifier)
            .studioFocusRing(interactions, shape, enabled, if (primaryAction) visual.onAction else colors.primary)
            .semantics { role = Role.Button },
        shape = shape,
        color = when {
            primaryAction -> visual.action
            accented && enabled -> colors.primaryContainer
            else -> visual.panel
        },
        contentColor = when {
            !enabled -> colors.onSurface.copy(alpha = .38f)
            primaryAction -> visual.onAction
            accented -> colors.onPrimaryContainer
            visual.mode == StudioThemeMode.LIGHT -> colors.onSurfaceVariant
            else -> colors.onSurface
        },
        border = when {
            primaryAction -> BorderStroke(1.dp, visual.actionBorder)
            accented -> null
            else -> BorderStroke(1.dp, colors.outlineVariant)
        },
    ) {
        Row(Modifier.heightIn(min = 50.dp).studioPressScale(interactions, enabled).padding(horizontal = 10.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            StudioMark(icon, Modifier.size(20.dp))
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

// An editor and the app it builds. Use the theme surfaces for the screen and for the paper edge.
@Composable
private fun StudioIllustration() {
    val colors = MaterialTheme.colorScheme
    val ink = colors.primary
    val paper = colors.surface
    val shade = ink.copy(alpha = .38f).compositeOver(paper)
    Canvas(Modifier.size(134.dp, 98.dp)) {
        scale(size.width / 134f, size.height / 98f, pivot = Offset.Zero) {
            drawOval(ink.copy(alpha = .07f), Offset(20f, 79f), Size(97f, 11f))
            rotate(-9f, Offset(61f, 49f)) {
                drawRoundRect(shade, Offset(14f, 15f), Size(92f, 65f), CornerRadius(13f))
                drawRoundRect(Brush.linearGradient(listOf(shade, ink), Offset(22f, 5f), Offset(70f, 76f)),
                    Offset(14f, 11f), Size(92f, 65f), CornerRadius(13f))
                drawRoundRect(paper, Offset(19f, 28f), Size(82f, 43f), CornerRadius(9f))
                repeat(3) { drawCircle(paper.copy(alpha = 1f - it * .23f), 2.2f, Offset(26f + 7f * it, 20f)) }
                listOf(0f to 22f, 7f to 31f, 7f to 18f, 0f to 10f).forEachIndexed { i, (indent, width) ->
                    drawRoundRect(if (i == 1) ink else shade, Offset(30f + indent, 37f + i * 7f),
                        Size(width, 3.4f), CornerRadius(2f))
                }
            }
            rotate(11f, Offset(97f, 58f)) {
                drawRoundRect(ink.copy(alpha = .16f), Offset(72f, 33f), Size(43f, 59f), CornerRadius(11f))
                drawRoundRect(paper, Offset(75f, 26f), Size(43f, 64f), CornerRadius(11f))
                drawRoundRect(Brush.verticalGradient(listOf(ink, ink.copy(alpha = .76f)), 27f, 88f),
                    Offset(78f, 29f), Size(37f, 58f), CornerRadius(8f))
                drawRoundRect(colors.onPrimary.copy(alpha = .78f), Offset(91f, 80f), Size(11f, 2f), CornerRadius(1f))
                val triangle = listOf(Offset(93f, 48f), Offset(103f, 55f), Offset(93f, 62f))
                triangle.forEachIndexed { i, point ->
                    drawLine(colors.onPrimary, point, triangle[(i + 1) % 3], 3.5f, StrokeCap.Round)
                }
            }
        }
    }
}
