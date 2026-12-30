package dev.aah

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Offline fixture only. Reads a synthetic conversation, never invokes launch_app or another tool. */
@RunWith(AndroidJUnit4::class)
class StudioDeviceOutcomeCardDeviceTest : StudioUiFixture() {
    @Test fun foldedReceiptAndExpandedEvidenceSurviveReopening() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioDeviceReceipts") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp in 320..599)
        val language = requireNotNull(args.getString("studioReceiptLanguage"))
        require(language in setOf("zh", "en"))
        StudioPublicWorkRecordFixture.addDeviceReceiptExample(app, language == "zh")
        repeat(2) { launch ->
            // Unlike the shared helper, this fixture waits for a translated navigation control.
            instrumentation.setInTouchMode(true)
            val activity = instrumentation.startActivitySync(
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            try {
                assertEquals(language, activity.resources.configuration.locales[0].language)
                val expand = activity.getString(R.string.studio_public_work_expand)
                val collapse = activity.getString(R.string.studio_public_work_collapse)
                val handedOff = activity.getString(R.string.studio_device_work_open_handoff)
                val confirmed = activity.getString(R.string.studio_device_work_opened)
                val unknown = activity.getString(R.string.studio_device_work_unknown)
                assertTrue(confirmed.startsWith(if (language == "en") "Verified at execution:" else "执行时已核实："))
                assertTrue(handedOff.startsWith(if (language == "en") "Sent to Android." else "已交给系统打开"))
                // The history label is a literal on older base revisions. Once the navigation
                // localization PR lands, resolve its effective localized resource from Activity.
                val historyId = activity.resources.getIdentifier("studio_chat_history", "string", activity.packageName)
                val history = if (historyId == 0) "历史对话" else activity.getString(historyId)
                click(history)
                scrollTo(StudioPublicWorkRecordFixture.DEVICE_RECEIPT_TITLE)
                click(StudioPublicWorkRecordFixture.DEVICE_RECEIPT_TITLE)
                scrollTo(handedOff)
                assertFalse(current().any { it.matches(confirmed) })
                if (launch == 0) capture("device-receipt-$language-folded")
                scrollTo(expand)
                click(expand)
                scrollTo(confirmed)
                scrollTo(unknown)
                scrollTo(handedOff)
                if (launch == 0) capture("device-receipt-$language-details")
                scrollTo(collapse)
                click(collapse)
                scrollTo(handedOff)
                assertFalse(current().any { it.matches(confirmed) })
                assertFalse(current().any { "org.example.syntheticprivate" in it.text?.toString().orEmpty() })
            } catch (failure: Throwable) {
                runCatching { capture("device-receipt-$language-failure") }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
            }
        }
    }
}
