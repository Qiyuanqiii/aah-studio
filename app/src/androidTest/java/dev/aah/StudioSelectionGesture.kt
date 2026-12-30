package dev.aah

import android.app.Instrumentation
import android.graphics.PointF
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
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
    private fun <T : Any> waitFor(read: () -> T?): T {
        val stop = SystemClock.uptimeMillis() + 8000
        while (SystemClock.uptimeMillis() < stop) {
            main(read)?.let { return it }
            SystemClock.sleep(65)
        }
        error("Missing native selection control or selection in the foreground")
    }
    private fun views(root: View): Sequence<View> = sequence {
        if (!root.isShown) return@sequence
        yield(root)
        if (root is ViewGroup) for (n in 0 until root.childCount) yieldAll(views(root.getChildAt(n)))
    }
    private fun visibleViews() = WindowInspector.getGlobalWindowViews().asSequence().flatMap(::views)
    private fun body(text: String) = visibleViews().filterIsInstance<TextView>().firstOrNull { it.isTextSelectable && it.text.toString() == text }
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

    fun selectAndDrag(text: String): String {
        val char = waitFor { body(text)?.takeIf { it.layout != null }?.let { v ->
            val p = glyph(v, 0); val next = glyph(v, 1); PointF((p.x + next.x) / 2f, p.y)
        } }
        var down = SystemClock.uptimeMillis()
        pointer(down, MotionEvent.ACTION_DOWN, char)
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 200L)
        pointer(down, MotionEvent.ACTION_UP, char)
        val initial = waitFor { body(text)?.let(::selection) }
        val movement = waitFor {
            val v = body(text) ?: return@waitFor null
            handle("selection_start_handle") ?: return@waitFor null
            val end = handle("selection_end_handle") ?: return@waitFor null
            val pos = origin(end)
            val from = PointF(pos[0] + end.width / 2f, pos[1] + end.height / 2f)
            val destination = if (initial.second < text.length - 2) text.length - 2 else (initial.first + 2)
            from to (glyph(v, destination).x - glyph(v, initial.second).x)
        }
        down = SystemClock.uptimeMillis()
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
        val changed = waitFor { body(text)?.let(::selection)?.takeIf { it != initial && it.second - it.first < text.length } }
        return text.substring(changed.first, changed.second)
    }

    fun quoteThroughAccessibility(text: String) {
        waitFor {
            val view = body(text) ?: return@waitFor null
            if (view.createAccessibilityNodeInfo().actionList.none { it.id == R.id.studio_quote_selected_text }) null
            else view.performAccessibilityAction(R.id.studio_quote_selected_text, null)
        }.let { assertTrue("Quote selection accessibility action was not handled", it) }
    }
}
