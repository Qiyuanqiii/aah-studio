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
        withStudio(phone = true) { verifyOwnConversation() }
        // A second Activity loads the same private store; full OS process cold-start is verified separately.
        withStudio(phone = true) {
            verifyOwnConversation()
            switchWithoutArchivedTextBleedingThrough()
            verifyOwnConversation()
            workAppearsInEarlierPagesWhileRecordStaysOpen()
        }
    }

    private fun verifyOwnConversation() {
        openConversation(CHRONICLE_FIRST)
        scrollTo(CHRONICLE_FOURTH)
        scrollTo(FOURTH_REPLY)
        scrollTo(CHRONICLE_THIRD)
        scrollTo(CHRONICLE_SECOND)
        val firstPrompt = scrollTo(CHRONICLE_FIRST)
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
        scrollTo(older)
        assertFalse(current().any { it.matches(firstTool) })
        capture("chronicle-latest-page")
        click(older)
        scrollTo(firstTool)
        capture("chronicle-first-tool")
        assertTrue(current().none { SECRET in it.text?.toString().orEmpty() })
        scrollTo(newer)
        click(newer)
        scrollTo(app.getString(R.string.studio_public_work_kind_build))
        assertTrue(current().any { it.matches("任务指令") })
        capture("chronicle-later-return")
    }

    private fun workAppearsInEarlierPagesWhileRecordStaysOpen() {
        val earlier = app.getString(R.string.studio_public_work_earlier_steps)
        val expand = app.getString(R.string.studio_public_work_expand)
        StudioPublicWorkRecordFixture.workWhileOpen(app).use { live ->
            openConversation(LIVE)
            scrollTo(expand)
            click(expand)
            scrollTo(app.getString(R.string.studio_public_work_kind_list_files))
            assertFalse(current().any { it.matches(earlier) })
            live.appendWithoutClosing()
            scrollTo(earlier)
            click(earlier)
            scrollTo(app.getString(R.string.studio_public_work_kind_verify_ui))
            scrollTo(app.getString(R.string.studio_public_work_kind_list_files))
            capture("chronicle-open-live-older-steps")
        }
    }

    private fun switchWithoutArchivedTextBleedingThrough() {
        click("历史对话")
        scrollTo(ISOLATED)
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
            click(ISOLATED)
            scrollTo(ISOLATED_REPLY)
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

    private fun openConversation(title: String) {
        click("历史对话")
        scrollTo(title)
        click(title)
        find("任务指令")
    }
}
