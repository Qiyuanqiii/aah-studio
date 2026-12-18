package dev.aah

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.StudioPublicWorkRecordFixture.CHRONICLE_FIRST
import dev.aah.StudioPublicWorkRecordFixture.CHRONICLE_SECOND
import dev.aah.StudioPublicWorkRecordFixture.CHRONICLE_THIRD
import dev.aah.StudioPublicWorkRecordFixture.CHRONICLE_FOURTH
import dev.aah.StudioPublicWorkRecordFixture.FOURTH_REPLY
import dev.aah.StudioPublicWorkRecordFixture.ISOLATED
import dev.aah.StudioPublicWorkRecordFixture.ISOLATED_REPLY
import dev.aah.StudioPublicWorkRecordFixture.SECRET
import dev.aah.lab.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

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
            openConversation(ISOLATED)
            scrollTo(ISOLATED_REPLY)
            assertFalse(current().any { it.matches(CHRONICLE_FIRST) || it.matches(CHRONICLE_FOURTH) })
            verifyOwnConversation()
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

    private fun openConversation(title: String) {
        click("历史对话")
        scrollTo(title)
        click(title)
        find("任务指令")
    }
}
