package dev.aah.lab

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun studioAwayFromTail(end: Int, position: Int, margin: Int) =
    end != Int.MAX_VALUE && end - position > margin

internal data class StudioReplyUpdate(
    val running: Boolean,
    val text: String,
    val requestId: Long? = null,
    val awaitingSavedReply: Boolean = false,
) {
    // A layout change, a restored archive, and a cleared stream are not new replies.
    fun addsReplyAfter(previous: StudioReplyUpdate) =
        (running || previous.running) && text.isNotBlank() &&
            (text != previous.text || (running && requestId != previous.requestId))
}

/** One reader per displayed turn. A completed checkpoint can precede its full display copy. */
internal class StudioReplyNotice(initial: StudioReplyUpdate) {
    private var previous = initial
    private var unread = false

    fun update(away: Boolean, current: StudioReplyUpdate): Boolean {
        if (!away) unread = false
        // A compacted preview may be empty or a prefix of the draft. Keep the live
        // baseline until the ledger answers, without treating a reopened turn as live.
        if (current.awaitingSavedReply && previous.running && previous.text.startsWith(current.text)) return unread
        if (away && current.addsReplyAfter(previous)) unread = true
        previous = current
        return unread
    }
}

@Composable
internal fun StudioConversationViewport(
    modifier: Modifier,
    scroll: ScrollState,
    blank: Boolean,
    reader: StudioConversationReader?,
    update: StudioReplyUpdate,
    onReturnToLatest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(modifier) {
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll).then(reader?.contentModifier() ?: Modifier)
                .padding(vertical = 10.dp, horizontal = 2.dp),
            verticalArrangement = if (blank) Arrangement.Center else Arrangement.spacedBy(16.dp),
            content = content,
        )
        if (!blank && LocalStudioActive.current) key(scroll) {
            if (reader != null) StudioReadingTracking(reader, scroll, update)
            ConversationJump(scroll, reader, update, onReturnToLatest,
                Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp))
        }
    }
}

@Composable
private fun ConversationJump(
    scroll: ScrollState, reader: StudioConversationReader?, update: StudioReplyUpdate,
    onReturnToLatest: () -> Unit, modifier: Modifier,
) {
    val margin = with(LocalDensity.current) { StudioTailMargin.roundToPx() }
    val away by remember(scroll, margin) {
        derivedStateOf { studioAwayFromTail(scroll.maxValue, scroll.value, margin) }
    }
    val latest by rememberUpdatedState(update)
    val notice = remember { StudioReplyNotice(update) }
    var unread by remember { mutableStateOf(false) }
    LaunchedEffect(scroll, margin) {
        snapshotFlow { away to latest }.collect { (detached, current) ->
            unread = notice.update(detached, current)
        }
    }
    // Keep this scope alive after the button fades, but cancel the jump when changing sessions.
    val scope = rememberCoroutineScope()
    val canResume by remember(reader, scroll, margin) {
        derivedStateOf {
            val target = reader?.resumeAt ?: -1
            target >= 0 && target <= scroll.maxValue && kotlin.math.abs(scroll.value - target) > margin
        }
    }
    // Let the final lines become unobstructed once the return shortcut has been offered.
    LaunchedEffect(reader, canResume, away) {
        if (reader != null && canResume && !away) {
            delay(6500)
            reader.resumeAt = -1
        }
    }
    val colors = MaterialTheme.colorScheme
    val ink = if (unread) colors.onPrimary else colors.onSurface
    BoxWithConstraints(modifier) {
        val roomForBoth = maxWidth >= 282.dp * LocalDensity.current.fontScale
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (reader != null && (!away || roomForBoth) && (canResume || (away && reader.restored && !unread))) {
                Surface(shape = CircleShape, color = colors.surfaceContainerHigh.copy(alpha = 1f),
                    contentColor = colors.primary, shadowElevation = 3.dp,
                    border = BorderStroke(1.dp, colors.outlineVariant)) {
                    val action = if (!canResume) Modifier else Modifier.studioControl(CircleShape) {
                        scope.launch {
                            scroll.animateScrollTo(reader.resumeAt.coerceIn(0, scroll.maxValue), tween(250))
                            reader.restored = true
                        }
                    }
                    Row(action.heightIn(min = 48.dp).padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StudioMark(if (canResume) StudioSymbol.History else StudioSymbol.Check, Modifier.size(17.dp), colors.primary)
                        Text(if (canResume) "上次阅读" else "已恢复进度", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            AnimatedVisibility(away, enter = fadeIn(tween(150)), exit = fadeOut(tween(100))) {
                Surface(
                    modifier = Modifier.testTag("studio-conversation-jump"),
                    shape = CircleShape, color = if (unread) colors.primary else colors.surfaceContainerHigh.copy(alpha = 1f),
                    contentColor = ink, shadowElevation = 4.dp,
                    border = BorderStroke(1.dp, if (unread) ink.copy(alpha = .22f) else colors.outlineVariant),
                ) {
                    Row(
                        Modifier.studioControl(CircleShape, enabled = away) {
                            scope.launch {
                                if (reader != null) {
                                    reader.resumeAt = scroll.value
                                    reader.restored = false
                                }
                                scroll.animateScrollTo(scroll.maxValue, tween(250))
                                // New chunks may have landed during the animation. A user drag cancels both steps.
                                scroll.scrollTo(scroll.maxValue)
                                onReturnToLatest()
                            }
                        }.heightIn(min = 48.dp).padding(horizontal = 16.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (unread) Spacer(Modifier.size(6.dp).background(ink, CircleShape))
                        Text(if (unread) "有新回复" else "回到底部", style = MaterialTheme.typography.labelLarge)
                        val angle = if (LocalLayoutDirection.current == LayoutDirection.Ltr) -90f else 90f
                        StudioMark(StudioSymbol.Back, Modifier.size(18.dp).rotate(angle), tint = ink)
                    }
                }
            }
        }
    }
}
