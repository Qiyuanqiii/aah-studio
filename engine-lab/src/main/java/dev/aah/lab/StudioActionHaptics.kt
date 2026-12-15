package dev.aah.lab

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView

@Composable
internal fun rememberStudioActionHaptics(enabled: Boolean, action: Any): StudioActionHaptics? {
    if (!enabled || !LocalStudioActive.current) return null
    val view = LocalView.current
    return remember(view, action) {
        // CONFIRM is a short, light acknowledgement on API 30+. Respect view and system settings.
        StudioActionHaptics { view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
    }
}

/** Only the clickable's synchronous dispatch of this finger-up can claim its feedback. */
internal class StudioActionHaptics(private val confirm: () -> Unit) {
    private var releasing = false

    inline fun duringRelease(dispatch: () -> Unit) {
        releasing = true
        try { dispatch() } finally { releasing = false }
    }

    // A local delete can finish after the dialog is gone. Only its own operation holds this receipt.
    fun claim(): (() -> Unit)? {
        if (!releasing) return null
        releasing = false
        var pending = true
        return {
            if (pending) {
                pending = false
                confirm()
            }
        }
    }
}

/** Observe, never consume: Compose still owns ripple, cancellation, accessibility and clicks. */
internal fun Modifier.studioActionTouch(haptics: StudioActionHaptics?): Modifier {
    if (haptics == null) return this
    return pointerInput(haptics) {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            if (down.type != PointerType.Touch) return@awaitEachGesture
            while (true) {
                val point = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                if (point.id != down.id || point.type != PointerType.Touch || point.isConsumed ||
                    point.isOutOfBounds(size, extendedTouchPadding) ||
                    (point.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                if (point.changedToUp()) {
                    // Clickable runs in Main. Never carry a release into another event or frame.
                    haptics.duringRelease { awaitPointerEvent(PointerEventPass.Final) }
                    break
                }
            }
        }
    }
}
