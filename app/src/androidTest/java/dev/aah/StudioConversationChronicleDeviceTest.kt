package dev.aah

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.StudioPublicWorkRecordFixture.CHRONICLE_FIRST
import dev.aah.StudioPublicWorkRecordFixture.CHRONICLE_SECOND
import dev.aah.StudioPublicWorkRecordFixture.CHRONICLE_THIRD
import dev.aah.StudioPublicWorkRecordFixture.CHRONICLE_FOURTH
import dev.aah.StudioPublicWorkRecordFixture.FOURTH_REPLY
import dev.aah.StudioPublicWorkRecordFixture.ISOLATED
import dev.aah.StudioPublicWorkRecordFixture.ISOLATED_REPLY
import dev.aah.StudioPublicWorkRecordFixture.LIVE
import dev.aah.StudioPublicWorkRecordFixture.SECRET
import dev.aah.lab.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Isolated Android user, no network and no stored conversation or model credentials. */
@RunWith(AndroidJUnit4::class)
class StudioConversationChronicleDeviceTest : StudioUiFixture() {
    @Test fun fourTurnsAndOlderToolStepsStayInTheirOwnConversation() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioChronicle") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp in 320..599)
        val store = StudioPublicWorkRecordFixture.createChronicle(app)
        assertFalse(store.readText().contains(SECRET))
        withStudio(phone = true) { verifyOwnConversation(capturePages = true) }
        // A second Activity loads the same private store; full OS process cold-start is verified separately.
        withStudio(phone = true) {
            verifyOwnConversation(capturePages = false)
            switchWithoutArchivedTextBleedingThrough()
            workAppearsInEarlierPagesWhileRecordStaysOpen()
        }
    }

    private fun verifyOwnConversation(capturePages: Boolean) {
        openConversation(CHRONICLE_FIRST)
        visibleChronicle(CHRONICLE_FOURTH)
        visibleChronicle(FOURTH_REPLY)
        visibleChronicle(CHRONICLE_THIRD)
        visibleChronicle(CHRONICLE_SECOND)
        val firstPrompt = visibleChronicle(CHRONICLE_FIRST)
        val promptBounds = Rect().also(firstPrompt::getBoundsInScreen)
        val expand = app.getString(R.string.studio_public_work_expand)
        val button = current().filter { it.matches(expand) }.map { node ->
            node to Rect().also(node::getBoundsInScreen)
        }.filter { (_, bounds) -> bounds.centerY() >= promptBounds.centerY() }
            .minByOrNull { (_, bounds) -> bounds.centerY() }?.first?.control()
        assertTrue("The first archived turn has its own expand button",
            button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        val older = app.getString(R.string.studio_public_work_earlier_steps)
        val newer = app.getString(R.string.studio_public_work_later_steps)
        val firstTool = app.getString(R.string.studio_public_work_kind_list_files)
        visibleChronicle(older)
        assertFalse(current().any { it.matches(firstTool) })
        if (capturePages) capture("chronicle-latest-page")
        clickChronicle(older)
        visibleChronicle(firstTool)
        if (capturePages) capture("chronicle-first-tool")
        assertTrue(current().none { SECRET in it.text?.toString().orEmpty() })
        visibleChronicle(newer)
        clickChronicle(newer)
        visibleChronicle(app.getString(R.string.studio_public_work_kind_build))
        assertTrue(current().any { it.matches(app.getString(R.string.studio_home_task_input)) })
        if (capturePages) capture("chronicle-later-return")
    }

    private fun workAppearsInEarlierPagesWhileRecordStaysOpen() {
        val earlier = app.getString(R.string.studio_public_work_earlier_steps)
        val expand = app.getString(R.string.studio_public_work_expand)
        StudioPublicWorkRecordFixture.workWhileOpen(app).use { live ->
            openConversation(LIVE)
            visibleChronicle(expand)
            clickChronicle(expand)
            visibleChronicle(app.getString(R.string.studio_public_work_kind_list_files))
            assertFalse(current().any { it.matches(earlier) })
            live.appendWithoutClosing()
            val olderBoundary = passedCount(115)
            val newerBoundary = passedCount(116)
            visibleChronicle(newerBoundary)
            assertFalse(current().any { it.matches(olderBoundary) })
            visibleChronicle(earlier)
            clickChronicle(earlier)
            visibleChronicle(olderBoundary)
            assertFalse(current().any { it.matches(newerBoundary) })
            visibleChronicle(app.getString(R.string.studio_public_work_kind_verify_ui))
            visibleChronicle(app.getString(R.string.studio_public_work_kind_list_files))
            capture("chronicle-open-live-older-steps")
        }
    }

    private fun passedCount(tests: Int): String = app.getString(R.string.studio_public_work_junit_counts,
        app.resources.getQuantityString(R.plurals.studio_public_work_junit_passed, tests, tests))

    private fun switchWithoutArchivedTextBleedingThrough() {
        click(app.getString(R.string.studio_chat_history))
        visibleChronicle(ISOLATED)
        val running = AtomicBoolean(true)
        val newSurfaces = AtomicInteger(0)
        val leak = AtomicReference<String?>(null)
        val sampler = thread(name = "synthetic-conversation-switch-observer") {
            while (running.get()) {
                runCatching {
                    val snapshot = current()
                    if (snapshot.any { it.matches(ISOLATED_REPLY) }) {
                        newSurfaces.incrementAndGet()
                        val marked = listOf(CHRONICLE_FIRST, CHRONICLE_SECOND, CHRONICLE_THIRD, CHRONICLE_FOURTH)
                            .firstOrNull { phrase -> snapshot.any { it.matches(phrase) } }
                        if (marked != null) leak.compareAndSet(null, marked)
                    }
                }
                SystemClock.sleep(12)
            }
        }
        try {
            clickChronicle(ISOLATED)
            visibleChronicle(ISOLATED_REPLY)
            // Continue across subsequent composition passes after the first observable new page.
            SystemClock.sleep(200)
        } finally {
            running.set(false)
            sampler.join(3000)
        }
        assertTrue("Observed the new conversation surface during the switch", newSurfaces.get() > 0)
        assertTrue("Old conversation was never observed with the new one", leak.get() == null)
        capture("chronicle-after-fast-switch")
    }

    // The normal settings helper accepts semantics returned while a scroll animation is
    // still moving. A chronicle page can be taller than one screen; act only on a settled
    // node actually on screen and reacquire it again after a screenshot or page transition.
    private fun visibleChronicle(label: String, requireClickable: Boolean = false): AccessibilityNodeInfo {
        fun ready(node: AccessibilityNodeInfo) = node.isVisibleToUser &&
            !Rect().also(node::getBoundsInScreen).isEmpty &&
            (!requireClickable || node.chronicleControl() != null)
        for (direction in listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP)) {
            for (step in 0 until 12) {
                ui.waitForIdle(240, 5000)
                val nodes = current()
                nodes.lastOrNull { it.matches(label) && ready(it) }?.let { return it }
                val scroller = nodes.firstOrNull { it.isScrollAwayCandidate(direction) }
                if (scroller == null || !scroller.performAction(direction.id)) break
                SystemClock.sleep(260)
            }
        }
        // A short list may never scroll. Its history and reply still arrive asynchronously.
        return find(label, ::ready)
    }

    private fun AccessibilityNodeInfo.isScrollAwayCandidate(direction: AccessibilityNodeInfo.AccessibilityAction) =
        isVisibleToUser && isScrollable && direction in actionList

    private fun AccessibilityNodeInfo.chronicleControl() =
        generateSequence(this) { it.parent }.firstOrNull { it.isClickable && it.isEnabled && it.isVisibleToUser }

    private fun clickChronicle(label: String) {
        val node = visibleChronicle(label, requireClickable = true)
        assertTrue("Could not click on-screen control: $label",
            node.chronicleControl()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        ui.waitForIdle(240, 5000)
    }

    private fun openConversation(title: String) {
        click(app.getString(R.string.studio_chat_history))
        visibleChronicle(title)
        clickChronicle(title)
        find(app.getString(R.string.studio_home_task_input))
    }
}
