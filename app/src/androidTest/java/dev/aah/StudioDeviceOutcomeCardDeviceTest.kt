package dev.aah

import dev.aah.lab.R
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Offline fixture only. Reads a synthetic conversation, never invokes launch_app or another tool. */
@RunWith(AndroidJUnit4::class)
class StudioDeviceOutcomeCardDeviceTest : StudioUiFixture() {
    @Test fun foldedReceiptAndExpandedEvidenceSurviveReopening() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioDeviceReceipts") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp in 320..599)
        StudioPublicWorkRecordFixture.addDeviceReceiptExample(app)
        val expand = app.getString(R.string.studio_public_work_expand)
        val collapse = app.getString(R.string.studio_public_work_collapse)
        val handedOff = app.getString(R.string.studio_device_work_open_handoff)
        val confirmed = app.getString(R.string.studio_device_work_opened)
        val unknown = app.getString(R.string.studio_device_work_unknown)
        repeat(2) { launch ->
            withStudio(phone = true) {
                click("历史对话")
                scrollTo(StudioPublicWorkRecordFixture.DEVICE_RECEIPT_TITLE)
                click(StudioPublicWorkRecordFixture.DEVICE_RECEIPT_TITLE)
                scrollTo(handedOff)
                assertFalse(current().any { it.matches(confirmed) })
                if (launch == 0) capture("device-receipt-folded")
                scrollTo(expand)
                click(expand)
                scrollTo(confirmed)
                scrollTo(unknown)
                scrollTo(handedOff)
                if (launch == 0) capture("device-receipt-details")
                scrollTo(collapse)
                click(collapse)
                scrollTo(handedOff)
                assertFalse(current().any { it.matches(confirmed) })
                assertFalse(current().any { "org.example.syntheticprivate" in it.text?.toString().orEmpty() })
            }
        }
    }
}
