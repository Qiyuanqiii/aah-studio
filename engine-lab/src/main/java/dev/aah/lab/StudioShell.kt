package dev.aah.lab

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.LocalTime

internal enum class StudioPage(val title: String, val symbol: StudioSymbol) {
    HOME("首页", StudioSymbol.Home),
    SESSION("会话", StudioSymbol.Chat),
    PROJECTS("工程", StudioSymbol.Folder),
}

@Composable
internal fun StudioShell(
    page: StudioPage,
    onPage: (StudioPage) -> Unit,
    projectName: String?,
    artifactName: String?,
    running: Boolean,
    homeText: String,
    onHomeText: (String) -> Unit,
    onHomeSend: () -> Unit,
    onContinue: () -> Unit,
    onChooseMode: () -> Unit,
    onSettings: () -> Unit,
    homeEnabled: Boolean = !running,
    content: @Composable (StudioPage) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val keyboardVisible = WindowInsets.ime.getBottom(density) > 0
    val state = rememberSaveableStateHolder()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val slide = with(density) { 16.dp.roundToPx() }
    val navigate: (StudioPage) -> Unit = { next ->
        if (next != page) {
            focus.clearFocus()
            keyboard?.hide()
            onPage(next)
        }
    }

    Surface(Modifier.fillMaxSize(), color = colors.background) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
            val compactWithKeyboard = keyboardVisible && maxHeight < 310.dp
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (!compactWithKeyboard) PhoneHeader(page, navigate, onSettings)
                AnimatedContent(
                    targetState = page,
                    modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds(),
                    transitionSpec = {
                        val direction = if ((targetState.ordinal > initialState.ordinal) xor rtl) 1 else -1
                        (fadeIn(tween(170)) + slideInHorizontally(spring(stiffness = 580f)) {
                            direction * slide
                        } togetherWith fadeOut(tween(105)) + slideOutHorizontally(tween(145)) {
                            -direction * slide
                        }).apply { targetContentZIndex = 1f }
                    },
                    label = "phone destinations",
                ) { destination ->
                    state.SaveableStateProvider(destination.name) {
                        if (destination == StudioPage.HOME) {
                            StudioHome(projectName, artifactName, running, homeEnabled, homeText,
                                onHomeText, onHomeSend, onContinue, onChooseMode)
                        } else {
                            content(destination)
                        }
                    }
                }
                if (!keyboardVisible) PhoneNavigation(page, navigate)
            }
        }
    }
}

@Composable
private fun PhoneHeader(page: StudioPage, onPage: (StudioPage) -> Unit, onSettings: () -> Unit) {
    val home = page == StudioPage.HOME
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PhoneIconButton(
            symbol = if (home) StudioSymbol.Menu else StudioSymbol.Back,
            label = if (home) "打开工程列表" else "返回首页",
            tint = colors.onSurface,
            fill = colors.surfaceContainerLow,
            onClick = { onPage(if (home) StudioPage.PROJECTS else StudioPage.HOME) },
        )
        Text(
            if (home) "AAH Studio" else page.title,
            modifier = Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
            color = colors.onBackground,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        PhoneIconButton(StudioSymbol.Settings, "模型与界面设置", colors.onSurface,
            colors.surfaceContainerLow, onSettings)
    }
}

@Composable
private fun PhoneNavigation(page: StudioPage, onPage: (StudioPage) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(28.dp)
    Surface(
        modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 3.dp, bottom = 7.dp),
        shape = shape,
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 5.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StudioPage.entries.forEach { destination ->
                val active = page == destination
                val interactions = remember { MutableInteractionSource() }
                val pressed by interactions.collectIsPressedAsState()
                val iconScale by animateFloatAsState(if (pressed) .87f else 1f,
                    spring(stiffness = 850f), label = "tab press")
                val background by animateColorAsState(
                    if (active) colors.primaryContainer else Color.Transparent,
                    spring(stiffness = 650f), label = "selected destination",
                )
                val tint by animateColorAsState(
                    if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    spring(stiffness = 650f), label = "destination ink",
                )
                Column(
                    Modifier.weight(1f).heightIn(min = 54.dp).clip(RoundedCornerShape(22.dp))
                        .selectable(active, role = Role.Tab, interactionSource = interactions,
                            indication = ripple(), onClick = { onPage(destination) })
                        .padding(vertical = 3.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        Modifier.size(width = 52.dp, height = 27.dp).background(background, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        StudioMark(destination.symbol, Modifier.size(20.dp).graphicsLayer {
                            scaleX = iconScale
                            scaleY = iconScale
                        }, tint)
                    }
                    Spacer(Modifier.height(1.dp))
                    Text(destination.title, style = MaterialTheme.typography.labelMedium, color = tint,
                        textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun StudioHome(
    projectName: String?,
    artifactName: String?,
    running: Boolean,
    homeEnabled: Boolean,
    value: String,
    onValue: (String) -> Unit,
    onSend: () -> Unit,
    onContinue: () -> Unit,
    onChooseMode: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val greeting = when (LocalTime.now().hour) {
        in 0..5 -> "夜深了"
        in 6..10 -> "早上好"
        in 11..13 -> "中午好"
        in 14..17 -> "下午好"
        else -> "晚上好"
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val viewportHeight = maxHeight
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = viewportHeight)
                    .padding(horizontal = 22.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    greeting, Modifier.semantics { heading() },
                    style = MaterialTheme.typography.displaySmall,
                    color = colors.onBackground,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(23.dp))
                PhoneProjectCard(
                    title = when {
                        running -> "查看正在运行的任务"
                        !projectName.isNullOrBlank() -> "继续 $projectName"
                        else -> "打开工程"
                    },
                    detail = if (running) projectName else artifactName,
                    onClick = onContinue,
                )
            }
        }
        PhoneComposer(
            value, onValue, "给 AAH 一条指令", "新任务指令", "发送任务", onSend,
            modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth()
                .padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 6.dp),
            canSend = homeEnabled && value.isNotBlank(),
            onChooseMode = onChooseMode,
            modeEnabled = homeEnabled,
        )
    }
}

@Composable
internal fun PhoneProjectCard(
    title: String,
    detail: String?,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .982f else 1f,
        spring(stiffness = 800f), label = "project card press")
    val shape = RoundedCornerShape(23.dp)
    val ink = Color(0xFFF9F7FF)
    val plate = Brush.linearGradient(listOf(Color(0xFF30286D), Color(0xFF4B3B9D)))
    Box(
        Modifier.widthIn(max = 476.dp).fillMaxWidth().graphicsLayer {
            scaleX = scale
            scaleY = scale
            alpha = if (enabled) 1f else .7f
        }
            .clip(shape).background(plate).border(1.dp, Color(0xFF7664CB), shape)
            .clickable(enabled = enabled, interactionSource = interactions, indication = ripple(color = ink),
                role = Role.Button, onClick = onClick),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 114.dp).padding(start = 18.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge, color = ink,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!detail.isNullOrBlank()) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = Color(0xFFE1D9FF),
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            FolderIllustration(Modifier.size(width = 79.dp, height = 77.dp))
            StudioMark(StudioSymbol.Chevron, Modifier.size(16.dp), ink)
        }
    }
}

@Composable
private fun FolderIllustration(modifier: Modifier) {
    Canvas(modifier) {
        scale(size.width / 80f, size.height / 80f, pivot = Offset.Zero) {
            rotate(-8f, Offset(42f, 41f)) {
                val back = Path().apply {
                    moveTo(9f, 56f)
                    lineTo(9f, 26f)
                    quadraticTo(9f, 21f, 14f, 21f)
                    lineTo(30f, 21f)
                    quadraticTo(33f, 21f, 36f, 24f)
                    lineTo(41f, 29f)
                    lineTo(66f, 29f)
                    quadraticTo(71f, 29f, 71f, 34f)
                    lineTo(71f, 57f)
                    quadraticTo(71f, 63f, 65f, 63f)
                    lineTo(15f, 63f)
                    quadraticTo(9f, 63f, 9f, 56f)
                    close()
                }
                drawOval(Color(0xFF211B57).copy(alpha = .42f), Offset(8f, 55f), Size(64f, 14f))
                drawPath(back, Color(0xFF8874E6))
                drawRoundRect(Color(0xFFE7DEF9), Offset(18f, 25f), Size(42f, 28f), CornerRadius(3f))
                rotate(7f, Offset(48f, 35f)) {
                    drawRoundRect(Color(0xFFF8F3FF), Offset(33f, 23f), Size(31f, 30f), CornerRadius(3f))
                    drawRoundRect(Color(0xFFAB98E3), Offset(39f, 29f), Size(15f, 2f), CornerRadius(1f))
                    drawRoundRect(Color(0xFFCCBEEF), Offset(39f, 34f), Size(10f, 2f), CornerRadius(1f))
                }
                val front = Path().apply {
                    moveTo(11f, 37f)
                    lineTo(68f, 37f)
                    quadraticTo(73f, 37f, 73f, 42f)
                    lineTo(69f, 59f)
                    quadraticTo(68f, 64f, 63f, 64f)
                    lineTo(15f, 64f)
                    quadraticTo(10f, 64f, 9f, 59f)
                    lineTo(6f, 43f)
                    quadraticTo(5f, 37f, 11f, 37f)
                    close()
                }
                drawPath(front, Brush.verticalGradient(
                    listOf(Color(0xFFDDD2FF), Color(0xFFA897F2)), startY = 37f, endY = 64f,
                ))
                drawRoundRect(Color(0xFFF2EAFF), Offset(18f, 48f), Size(15f, 3f), CornerRadius(1.5f))
            }
        }
    }
}

@Composable
internal fun PhoneComposer(
    value: String,
    onValue: (String) -> Unit,
    placeholder: String,
    description: String,
    sendLabel: String,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    canSend: Boolean = true,
    editable: Boolean = true,
    onChooseMode: (() -> Unit)? = null,
    modeEnabled: Boolean = true,
    onCancel: (() -> Unit)? = null,
    sendSymbol: StudioSymbol = StudioSymbol.Send,
) {
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(25.dp)
    val border by animateColorAsState(
        if (focused) colors.primary else colors.outlineVariant,
        spring(stiffness = 700f), label = "composer outline",
    )
    val send = {
        if (canSend) {
            focusManager.clearFocus()
            keyboard?.hide()
            onSend()
        }
    }
    Row(
        modifier.background(colors.surface, shape).border(1.dp, border, shape)
            .padding(start = if (onChooseMode == null) 14.dp else 4.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onChooseMode != null) {
            PhoneIconButton(
                StudioSymbol.Plus, "选择任务模式",
                if (modeEnabled) colors.onSurface else colors.onSurface.copy(alpha = .38f),
                colors.surfaceContainerLow,
                onClick = {
                    focusManager.clearFocus()
                    keyboard?.hide()
                    onChooseMode()
                },
                enabled = modeEnabled,
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValue,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp).onFocusChanged { focused = it.isFocused }
                .semantics { contentDescription = description },
            enabled = editable,
            textStyle = MaterialTheme.typography.bodyLarge.copy(
                color = if (editable) colors.onSurface else colors.onSurfaceVariant,
            ),
            cursorBrush = SolidColor(colors.primary),
            maxLines = 3,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            decorationBox = { innerTextField ->
                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        Text(
                            placeholder, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyLarge,
                            color = colors.onSurfaceVariant,
                            textAlign = if (onChooseMode != null && !focused) TextAlign.Center else TextAlign.Start,
                            maxLines = if (onChooseMode != null) 1 else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    innerTextField()
                }
            },
        )
        if (onCancel != null) {
            PhoneIconButton(StudioSymbol.Stop, "取消任务", colors.onErrorContainer, colors.errorContainer, onCancel)
        } else {
            PhoneIconButton(
                sendSymbol, sendLabel,
                if (canSend) colors.onPrimary else colors.onSurfaceVariant.copy(alpha = .65f),
                if (canSend) colors.primary else colors.surfaceContainerLow,
                onClick = send, enabled = canSend,
            )
        }
    }
}

@Composable
private fun PhoneIconButton(
    symbol: StudioSymbol,
    label: String,
    tint: Color,
    fill: Color,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .9f else 1f,
        spring(stiffness = 900f), label = "icon press")
    Box(
        Modifier.size(48.dp).clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, interactionSource = interactions,
                indication = ripple(), onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(40.dp).graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
                .background(fill, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            StudioMark(symbol, Modifier.size(20.dp), tint)
        }
    }
}
