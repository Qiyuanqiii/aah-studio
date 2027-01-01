package dev.aah

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.ModelVault
import dev.aah.lab.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** Opt in on a fresh, isolated tablet emulator. No provider calls or external activity. */
@RunWith(AndroidJUnit4::class)
class StudioDeskDockDeviceTest : StudioUiFixture() {
    @Test fun cancellingProjectCreationKeepsTheSelectedTaskGroup() {
        val screen = app.resources.configuration
        assumeTrue(args.getString("studioUiEmpty") == "true")
        assumeTrue(screen.screenWidthDp >= 940 && screen.screenHeightDp >= 520)
        withStudio {
            val tasks = app.getString(R.string.studio_home_tasks)
            tap(app.getString(R.string.studio_open_navigation))
            tap(tasks)
            find(tasks) { it.isHeading }
            click("等我处理")
            target("等我处理", selected = true)
            val launches = mutableListOf<String?>()
            val monitor = object : Instrumentation.ActivityMonitor() {
                override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
                    launches += intent.action
                    return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
            }
            instrumentation.addMonitor(monitor)
            try {
                click(app.getString(R.string.studio_home_new_project))
                instrumentation.waitForIdleSync()
                assertEquals(listOf(Intent.ACTION_OPEN_DOCUMENT_TREE), launches)
                find(tasks) { it.isHeading }
                settledBounds("等我处理") { it.isSelected }
                back()
                find(app.getString(R.string.studio_home_task_input)) { it.control()?.isEditable == true }
            } finally {
                instrumentation.removeMonitor(monitor)
            }
        }
    }

    @Test fun dockingAndFoldingKeepTheSameDraftAndReachableActions() {
        val screen = app.resources.configuration
        assumeTrue(args.getString("studioUiEmpty") == "true")
        assumeTrue(screen.screenWidthDp >= 940 && screen.screenHeightDp >= 520)
        withStudio {
            check(ModelVault(app).load() == null) { "A clean test installation is required" }
            val input = app.getString(R.string.studio_home_task_input)
            val grip = app.getString(R.string.studio_dock_move)
            val reset = app.getString(R.string.studio_dock_reset)
            val open = app.getString(R.string.studio_open_navigation)
            val close = app.getString(R.string.studio_home_close_nav)
            val fold = app.getString(R.string.studio_dock_fold)
            val restore = app.getString(R.string.studio_dock_restore)
            val draft = "Keep this local draft while docking."
            fun editor() = requireNotNull(find(input) { it.control()?.isEditable == true }.control())
            check(editor().text.isNullOrEmpty()) { "Refusing to replace an existing draft" }
            assertTrue(editor().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, draft)
            }))
            find(draft)
            if (current().any { it.matches(close) }) tap(close)
            val origin = settledBounds(grip) { it.isEnabled }
            assertEquals(origin, target(grip))
            val before = settledBounds(input) { it.isEditable }
            tap(open)
            target(close)
            val after = settledBounds(input) { it.isEditable }
            assertFalse("The sidebar must make room instead of covering the editor", before == after)
            assertEquals(draft, editor().text.toString())
            capture("dock-open")

            val metrics = app.resources.displayMetrics
            val distance = if (origin.centerX() < metrics.widthPixels / 2) .7f else -.7f
            drag(origin, metrics.widthPixels * distance, 44 * metrics.density)
            val opposite = settledBounds(grip) { it.isEnabled }
            assertTrue(abs(opposite.centerX() - origin.centerX()) > metrics.widthPixels / 2)
            assertTrue("A drag must not turn into a tap", opposite.centerY() > origin.centerY())
            assertFalse(Rect.intersects(opposite, target(close)))
            assertEquals(draft, editor().text.toString())
            capture("dock-moved")

            val control = requireNotNull(find(grip).control())
            val action = control.actionList.single { it.label?.toString() == reset }
            assertTrue(control.performAction(action.id))
            assertEquals(origin, settledBounds(grip) { it.isEnabled })
            tap(fold)
            target(restore)
            assertFalse(current().any { it.isEditable || it.matches(close) || it.matches(fold) })
            capture("dock-folded")
            back()
            assertEquals(after, settledBounds(input) { it.isEditable })
            assertEquals(draft, editor().text.toString())
            tap(close)
            target(open)
            tap(fold)
            tap(restore)
            assertEquals(before, settledBounds(input) { it.isEditable })
            tap(fold)
            target(restore)
            val tasks = app.getString(R.string.studio_home_tasks)
            tap(tasks)
            find(tasks) { it.isHeading }
            assertFalse(current().any { it.matches(restore) || it.matches(fold) })
            back()
            assertEquals(before, settledBounds(input) { it.isEditable })
            assertEquals(draft, editor().text.toString())
            clearComposerDraft()
        }
    }

    private fun drag(from: Rect, dx: Float, dy: Float) {
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, fraction: Float) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                from.exactCenterX() + dx * fraction, from.exactCenterY() + dy * fraction, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN, 0f)
        for (step in 1..10) send(MotionEvent.ACTION_MOVE, step / 10f)
        send(MotionEvent.ACTION_UP, 1f)
    }
}
