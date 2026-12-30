package dev.aah

import dev.aah.lab.R

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import kotlin.math.roundToInt

/** Shared opt-in controls for an isolated emulator. Never navigate outside the application. */
abstract class StudioUiFixture {
    protected val args = InstrumentationRegistry.getArguments()
    protected val instrumentation = InstrumentationRegistry.getInstrumentation()
    protected val app = instrumentation.targetContext
    protected val ui by lazy { instrumentation.uiAutomation }

    protected fun withStudio(phone: Boolean = false, composerDescription: String = app.getString(R.string.studio_home_task_input),
        block: () -> Unit) {
        assumeTrue(args.getString("studioUi") == "true")
        if (phone) assumeTrue(app.resources.configuration.screenWidthDp < 600)
        // A previous ACTION_FOCUS can leave the display in keyboard mode across test runs.
        // Start each touch scenario without auto-focusing the first editable field.
        instrumentation.setInTouchMode(true)
        val activity = instrumentation.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            find(composerDescription)
            block()
        } catch (failure: Throwable) {
            // Keep the failing screen before finishing the activity. Preserve the original assertion.
            runCatching { capture("failure") }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun nodes(root: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> = buildList {
        if (root == null) return@buildList
        if (root.isVisibleToUser) add(root)
        for (i in 0 until root.childCount) addAll(nodes(root.getChild(i)))
    }

    protected fun current(): List<AccessibilityNodeInfo> {
        // The IME and page transitions can leave cached children from the previous layout.
        if (Build.VERSION.SDK_INT >= 34) ui.clearCache()
        return nodes(ui.rootInActiveWindow).filter { it.packageName == app.packageName }
    }
    protected fun AccessibilityNodeInfo.matches(label: String) = text?.toString() == label || contentDescription?.toString() == label

    @Suppress("DEPRECATION")
    protected fun AccessibilityNodeInfo.chosen() = isChecked || isSelected

    protected fun find(label: String, ready: (AccessibilityNodeInfo) -> Boolean = { true }): AccessibilityNodeInfo {
        val timeout = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < timeout) {
            current().lastOrNull { it.matches(label) && ready(it) }?.let { return it }
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label")
    }

    protected fun AccessibilityNodeInfo.control() =
        generateSequence(this) { it.parent }.firstOrNull { it.isClickable || it.isSelected || it.isCheckable }

    // Compose can expose the radio icon as a sibling of the label. The row owns the checked state.
    protected fun AccessibilityNodeInfo.radioControl() =
        generateSequence(this) { it.parent }.firstOrNull { it.isCheckable }

    protected fun radio(label: String) = scrollTo(label).radioControl()
        ?: error("Missing radio semantics: $label")

    protected fun selectRadio(label: String) {
        scrollTo(label)
        click(label)
        // A click can finish before Compose publishes the new selection to accessibility.
        find(label) { it.radioControl()?.chosen() == true }
    }

    protected fun AccessibilityNodeInfo.bounds() = Rect().also { getBoundsInScreen(it) }

    // Keyboard and page animations can move controls without emitting accessibility events.
    protected fun settledBounds(label: String, ready: (AccessibilityNodeInfo) -> Boolean): Rect {
        var last: Rect? = null
        var stableSince = 0L
        find(label) { node ->
            val control = node.control() ?: return@find false
            if (!control.refresh() || !ready(control)) {
                last = null
                return@find false
            }
            val bounds = control.bounds()
            val now = SystemClock.uptimeMillis()
            if (last != bounds) {
                last = bounds
                stableSince = now
            }
            !bounds.isEmpty && now - stableSince >= 300
        }
        return requireNotNull(last)
    }

    protected fun target(label: String, selected: Boolean = false): Rect {
        val minimum = (48 * app.resources.displayMetrics.density).roundToInt()
        val rect = Rect()
        find(label) {
            val control = it.control() ?: return@find false
            if (!control.refresh() || !control.isVisibleToUser) return@find false
            control.getBoundsInScreen(rect)
            (!selected || control.isSelected) && rect.width() >= minimum && rect.height() >= minimum
        }
        val visible = current().filter { it.matches(label) }.mapNotNull { it.control() }.distinct()
        assertEquals("Expected a single reachable control: $label", 1, visible.size)
        return rect
    }

    // ACTION_CLICK bypasses pointer hit testing. A transparent toolbar must not intercept either anchor.
    protected fun tap(label: String) {
        val hit = settledBounds(label) { it.isEnabled }
        assertEquals("Hit area changed for $label", hit, target(label))
        val downTime = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                hit.exactCenterX(), hit.exactCenterY(), 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
    }

    protected fun click(label: String) {
        fun target(node: AccessibilityNodeInfo) = generateSequence(node) { it.parent }
            .firstOrNull { it.isClickable && it.isEnabled }
        val node = find(label) { target(it) != null }
        assertTrue("Could not click $label", target(node)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        ui.waitForIdle(180, 5000)
    }

    /**
     * Accessibility ACTION_CLICK reports dispatch, not completion of Compose's next frame.
     * Keep negative UI assertions strict: wait for the live composer and both quote
     * indicators to remain absent together, rather than querying a stale tree once.
     */
    protected fun awaitQuoteRemoved(composer: String, remove: String, title: String? = null) {
        var absentSince: Long? = null
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            val nodes = current()
            val ready = nodes.any { it.matches(composer) && it.control()?.isEditable == true } &&
                nodes.none { it.matches(remove) || (title != null && it.matches(title)) }
            val now = SystemClock.uptimeMillis()
            absentSince = if (ready) absentSince ?: now else null
            if (absentSince?.let { now - it >= 350 } == true) return
            SystemClock.sleep(80)
        }
        error("Quote removal did not settle in the visible composer: $remove / $title")
    }

    /**
     * Exercise exactly one removal through the chosen input mode on the same visible button.
     * The accessibility path must never fall back to touch if dispatch or removal fails.
     */
    protected fun removeQuote(composer: String, remove: String, title: String, viaAccessibility: Boolean = false) {
        find(title)
        if (viaAccessibility) {
            // Require the same reachable 48dp close control as the touch test before
            // dispatching ACTION_CLICK. Then verify the actual outcome independently.
            assertEquals("Quote close button moved before accessibility action",
                settledBounds(remove) { it.isEnabled }, target(remove))
            click(remove)
        } else {
            tap(remove)
        }
        awaitQuoteRemoved(composer, remove, title)
    }

    // Drafts survive Activity.finish() and the CI phone/tablet profiles share one install.
    // Only remove the draft created by the current scenario, through the composer.
    protected fun clearComposerDraft() {
        click(app.getString(R.string.studio_home_add_attachment))
        click(app.getString(R.string.studio_home_clear_draft))
        find(app.getString(R.string.studio_home_draft_cleared))
    }

    protected fun back() {
        assertTrue(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        ui.waitForIdle(180, 5000)
    }

    protected fun capture(name: String) {
        if (args.getString("studioUiShots") != "true") return
        ui.waitForIdle(300, 5000)
        val image = requireNotNull(ui.takeScreenshot())
        try {
            val profile = args.getString("studioCiProfile")?.let {
                require(it.matches(Regex("(phone|tablet)-[a-f0-9]{8}")))
                "$it-"
            }.orEmpty()
            app.cacheDir.resolve("studio-ui-$profile$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    /** Search both ways: a settings form may restore its earlier scroll offset. */
    protected fun scrollTo(label: String): AccessibilityNodeInfo {
        for (direction in listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP)) {
            for (page in 0 until 8) {
                val nodes = current()
                nodes.lastOrNull { it.matches(label) }?.let { return it }
                val form = nodes.firstOrNull { it.isScrollable && direction in it.actionList } ?: break
                if (!form.performAction(direction.id)) break
                ui.waitForIdle(180, 5000)
            }
        }
        return find(label)
    }
}
