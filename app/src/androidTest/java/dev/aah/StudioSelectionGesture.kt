package dev.aah

import android.app.Instrumentation
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.widget.TextView
import dev.aah.lab.R
import org.junit.Assert.assertTrue

/** Observe (do not set) TextView's real selection after touch and a drag of the system handle. */
internal class StudioSelectionGesture(private val instrumentation: Instrumentation) {
    private fun <T> main(read: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(read) }
        return checkNotNull(result).getOrThrow()
    }
    private fun <T : Any> waitFor(reason: () -> String = { "Missing native selection control or selection in the foreground" }, read: () -> T?): T {
        val stop = SystemClock.uptimeMillis() + 8000
        while (SystemClock.uptimeMillis() < stop) {
            main(read)?.let { return it }
            SystemClock.sleep(65)
        }
        error(reason())
    }
    private fun views(root: View): Sequence<View> = sequence {
        if (!root.isShown) return@sequence
        yield(root)
        if (root is ViewGroup) for (n in 0 until root.childCount) yieldAll(views(root.getChildAt(n)))
    }
    private fun visibleViews() = WindowInspector.getGlobalWindowViews().asSequence().flatMap(::views)
    private fun body(text: String) = visibleViews().filterIsInstance<TextView>().firstOrNull {
        it.isTextSelectable && it.text.toString() == text && it.isAttachedToWindow && it.hasWindowFocus()
            && it.getGlobalVisibleRect(Rect())
    }
    private fun selection(v: TextView): Pair<Int, Int>? {
        val low = minOf(v.selectionStart, v.selectionEnd)
        val high = maxOf(v.selectionStart, v.selectionEnd)
        return if (low >= 0 && high in (low + 1)..v.length()) low to high else null
    }
    private fun handle(name: String): View? = visibleViews().firstOrNull { view ->
        view.id != View.NO_ID && runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull() == name
    }
    private fun origin(view: View) = IntArray(2).also(view::getLocationOnScreen)
    private fun glyph(v: TextView, offset: Int): PointF {
        val l = checkNotNull(v.layout)
        val pos = origin(v)
        val line = l.getLineForOffset(offset)
        return PointF(pos[0] + v.totalPaddingLeft - v.scrollX + l.getPrimaryHorizontal(offset),
            pos[1] + v.totalPaddingTop - v.scrollY + (l.getLineTop(line) + l.getLineBottom(line)) / 2f)
    }
    private fun pointer(start: Long, action: Int, at: PointF) {
        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, at.x, at.y, 0)
        try { event.source = InputDevice.SOURCE_TOUCHSCREEN; instrumentation.sendPointerSync(event) }
        finally { event.recycle() }
    }

    private fun beginSelection(text: String): Pair<Int, Int> {
        // Returning from a focusable Compose DropdownMenu can leave its outgoing popup
        // alive for a frame even when the underlying TextView is already discoverable.
        // Wait for the actual Activity window focus, stable layout and visible text.
        val target = waitFor { body(text)?.takeIf { it.layout != null && it.isLongClickable } }
        var last: PointF? = null
        var stableSince = 0L
        val char = waitFor {
            val v = body(text)?.takeIf { it === target && it.layout != null } ?: return@waitFor null
            val offset = if (text.length > 3) 2 else 0
            val p = glyph(v, offset); val next = glyph(v, offset + 1)
            val current = PointF((p.x + next.x) / 2f, p.y)
            val now = SystemClock.uptimeMillis()
            if (last != current) { last = current; stableSince = now }
            current.takeIf { now - stableSince >= 350 }
        }
        val events = mutableListOf<String>()
        var longPressed = false
        // Non-consuming probes installed only while this guarded emulator test presses.
        // Neither selects text nor handles the long press. They distinguish dispatch/cancellation
        // from native Editor/ActionMode failure without changing the selection assertion.
        main {
            check(target.isLongClickable && target.isTextSelectable)
            target.setOnTouchListener { _, e ->
                events += "${e.actionMasked}(${e.x.toInt()},${e.y.toInt()}) focus=${target.hasFocus()}"
                false
            }
            target.setOnLongClickListener { longPressed = true; false }
        }
        fun diagnostics(): String = main {
            "Native selection missing: pointer=$char, viewOrigin=${origin(target).contentToString()}, " +
                "layout=${target.width}x${target.height}, windowFocus=${target.hasWindowFocus()}, " +
                "focus=${target.hasFocus()}, buffer=${target.text.javaClass.simpleName}, " +
                "longPress=$longPressed, selection=${target.selectionStart}..${target.selectionEnd}, touch=$events"
        }
        var down = SystemClock.uptimeMillis()
        try {
            pointer(down, MotionEvent.ACTION_DOWN, char)
            try {
                // Do not release a long press while a loaded CI UI thread still has the
                // scheduled callback queued. Wait for that callback, not an arbitrary delay.
                waitFor(::diagnostics) { true.takeIf { longPressed } }
            } finally {
                pointer(down, MotionEvent.ACTION_UP, char)
            }
        } finally {
            main { target.setOnTouchListener(null); target.setOnLongClickListener(null) }
        }
        return waitFor(::diagnostics) { body(text)?.let(::selection) }
    }

    fun assertFixedClippedPreview(text: String) {
        val result = waitFor({ "Collapsed preview not visible" }) {
            body(text)?.takeIf { it.layout != null }?.let { Triple(it.maxLines, it.scrollX, it.scrollY) }
        }
        check(result == Triple(5, 0, 0)) { "Collapsed preview scrolled or lost its limit: $result" }
    }

    fun selectAllByTouch(text: String, platformLabel: String) {
        beginSelection(text)
        tapVisibleTextToolbarAction(platformLabel) {}
        // Confirm the real platform command expanded the native range, including any clipped
        // characters. Do not substitute a programmatic selection.
        waitFor({ "Native Select all did not cover the complete backing text" }) {
            body(text)?.let(::selection)?.takeIf { it == (0 to text.length) }
        }
    }

    fun selectAndDrag(text: String): String {
        val initial = beginSelection(text)
        val movement = waitFor({ "Native selection existed ($initial), but system drag handles were not visible" }) {
            val v = body(text) ?: return@waitFor null
            handle("selection_start_handle") ?: return@waitFor null
            val end = handle("selection_end_handle") ?: return@waitFor null
            val pos = origin(end)
            val from = PointF(pos[0] + end.width / 2f, pos[1] + end.height / 2f)
            val destination = if (initial.second < text.length - 1) text.length - 1 else initial.first + 1
            check(destination != initial.second) { "No distinct end-handle target in $initial" }
            from to (glyph(v, destination).x - glyph(v, initial.second).x)
        }
        val down = SystemClock.uptimeMillis()
        val (from, delta) = movement
        pointer(down, MotionEvent.ACTION_DOWN, from)
        var to = from
        for (n in 1..18) {
            to = PointF(from.x + delta * n / 18, from.y)
            pointer(down, MotionEvent.ACTION_MOVE, to)
            SystemClock.sleep(18)
        }
        SystemClock.sleep(180)
        pointer(down, MotionEvent.ACTION_UP, to)
        val changed = waitFor({ "Dragging the native selection handle did not change the selection ($initial)" }) { body(text)?.let(::selection)?.takeIf { it != initial && it.second - it.first < text.length } }
        return text.substring(changed.first, changed.second)
    }

    fun keyboardVisible(text: String): Boolean = main {
        body(text)?.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
    }

    private fun walk(node: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> = sequence {
        if (node == null) return@sequence
        yield(node)
        for (i in 0 until node.childCount) yieldAll(walk(node.getChild(i)))
    }

    private fun windows(): Sequence<AccessibilityNodeInfo> {
        val ui = instrumentation.uiAutomation
        return ui.windows.asSequence().flatMap { walk(it.root) } + walk(ui.rootInActiveWindow)
    }

    private fun touchRect(node: AccessibilityNodeInfo): Rect? {
        if (!node.isVisibleToUser) return null
        val button = generateSequence(node) { it.parent }.firstOrNull { it.isVisibleToUser && it.isClickable && it.isEnabled }
            ?: return null
        return Rect().also(button::getBoundsInScreen).takeUnless { it.isEmpty }
    }

    /**
     * At the CI phone's 393dp width all four known actions fit in one toolbar (including
     * the longer English captions). Require the real on-screen controls and reject labels
     * from the opposite locale; never infer success from the resource values alone.
     */
    fun assertToolbarLanguage(expected: Set<String>, forbidden: Set<String>, capture: () -> Unit) {
        val ui = instrumentation.uiAutomation
        val info = ui.serviceInfo
        val previous = info.flags
        info.flags = previous or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        ui.setServiceInfo(info)
        try {
            val deadline = SystemClock.uptimeMillis() + 10_000
            var observed = emptySet<String>()
            while (SystemClock.uptimeMillis() < deadline) {
                val nodes = windows().filter { touchRect(it) != null }.flatMap {
                    sequenceOf(it.text?.toString(), it.contentDescription?.toString()).filterNotNull()
                }.toSet()
                val local = main {
                    visibleViews().filter { view ->
                        view.getGlobalVisibleRect(Rect()) && generateSequence(view) { it.parent as? View }
                            .any { it.isShown && it.alpha > .8f && it.isClickable && it.isEnabled }
                    }.flatMap { view ->
                        sequenceOf((view as? TextView)?.text?.toString(), view.contentDescription?.toString()).filterNotNull()
                    }.toSet()
                }
                observed = nodes + local
                if (observed.containsAll(expected) && observed.intersect(forbidden).isEmpty()) {
                    capture()
                    return
                }
                SystemClock.sleep(100)
            }
            error("Native toolbar language mismatch: expected=$expected opposite=$forbidden visible=$observed")
        } finally {
            info.flags = previous
            ui.setServiceInfo(info)
        }
    }

    fun copyThroughVisibleToolbar(label: String) = tapVisibleTextToolbarAction(label) {}

    /** Exercise the actual platform floating toolbar (including its overflow), not our custom action. */
    fun quoteThroughVisibleToolbar(label: String, beforeTap: () -> Unit) =
        tapVisibleTextToolbarAction(label, beforeTap)

    private fun tapVisibleTextToolbarAction(label: String, beforeTap: () -> Unit) {
        val ui = instrumentation.uiAutomation
        val info = ui.serviceInfo
        val previous = info.flags
        info.flags = previous or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        ui.setServiceInfo(info)
        fun target(predicate: (AccessibilityNodeInfo) -> Boolean): Rect? =
            windows().filter(predicate).mapNotNull(::touchRect).firstOrNull()

        // Some Android versions expose the app-process toolbar as a non-focusable popup.
        // WindowInspector is the public diagnostic API; pointer input below still hits its
        // actual visible button. No private Editor/ActionMode methods are invoked.
        fun localButton(predicate: (View) -> Boolean): Rect? = main {
            visibleViews().filter(predicate).mapNotNull { v ->
                generateSequence(v) { it.parent as? View }.firstOrNull { it.isShown && it.alpha > .8f && it.isClickable &&
                    it.isEnabled && it.getGlobalVisibleRect(Rect()) }?.let { button ->
                    val pos = origin(button)
                    Rect(pos[0], pos[1], pos[0] + button.width, pos[1] + button.height).takeUnless { it.isEmpty }
                }
            }.firstOrNull()
        }
        fun actionTarget(): Rect? = target { it.text?.toString() == label || it.contentDescription?.toString() == label }
            ?: localButton { (it is TextView && it.text?.toString() == label) || it.contentDescription?.toString() == label }
        val resources = instrumentation.targetContext.resources
        val overflowId = resources.getIdentifier("floating_toolbar_open_overflow_description", "string", "android")
        val overflowLabels = setOf("More options", "更多选项", "更多") + if (overflowId == 0)
            emptySet() else setOf(resources.getString(overflowId))
        fun overflow(): Rect? = target {
            it.viewIdResourceName?.endsWith(":id/overflow") == true || it.contentDescription?.toString() in overflowLabels
        } ?: localButton { it.contentDescription?.toString() in overflowLabels }
        fun tap(rect: Rect) {
            val at = PointF(rect.exactCenterX(), rect.exactCenterY())
            val down = SystemClock.uptimeMillis()
            pointer(down, MotionEvent.ACTION_DOWN, at)
            pointer(down, MotionEvent.ACTION_UP, at)
        }
        try {
            var openedOverflow = false
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < deadline) {
                val direct = actionTarget()
                if (direct != null) {
                    beforeTap()
                    // Reacquire the control after the screenshot; never tap stale popup geometry.
                    val current = actionTarget() ?: error("Native toolbar action disappeared before touch: $label")
                    tap(current)
                    return
                }
                if (!openedOverflow) overflow()?.let { tap(it); openedOverflow = true }
                SystemClock.sleep(100)
            }
            val seen = windows().filter { it.isVisibleToUser }.mapNotNull {
                it.text?.toString()?.takeIf(String::isNotEmpty) ?: it.contentDescription?.toString()
            }.distinct().toList()
            error("No visible native toolbar action: $label, overflowOpened=$openedOverflow, visible labels=$seen")
        } finally {
            info.flags = previous
            ui.setServiceInfo(info)
        }
    }

    fun quoteThroughAccessibility(text: String) {
        // Exercise Android's published custom accessibility action via the real node rather
        // than bypassing accessibility dispatch by calling the View directly.
        val ui = instrumentation.uiAutomation
        val info = ui.serviceInfo
        val previous = info.flags
        info.flags = previous or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        ui.setServiceInfo(info)
        try {
            val deadline = SystemClock.uptimeMillis() + 8_000
            while (SystemClock.uptimeMillis() < deadline) {
                val node = windows().firstOrNull {
                    it.isVisibleToUser && it.text?.toString() == text &&
                        it.actionList.any { action -> action.id == R.id.studio_quote_selected_text }
                }
                if (node != null && node.performAction(R.id.studio_quote_selected_text)) return
                SystemClock.sleep(80)
            }
            error("Native accessibility quote action not exposed for selected body")
        } finally {
            info.flags = previous
            ui.setServiceInfo(info)
        }
    }
}
