package dev.aah

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StudioHomePlanDeviceTest : StudioUiFixture() {
    @Test fun configuredPlanKeepsTheModelNameInBothLayouts() {
        assumeTrue(args.getString("studioHomePlan") == "true")
        check(args.getString("studioUi") == "true")
        val tag = args.getString("studioHomeTag")
        check(tag == "en-US" || tag == "zh-CN")
        val english = tag == "en-US"
        val width = app.resources.configuration.screenWidthDp
        check(width in 320..599 || width >= 940)
        assertEquals(if (english) "en" else "zh", app.resources.configuration.locales[0].language)
        val phone = width < 600
        val model = StudioHomePlanFixture.MODEL
        val prefix = if (english) "ChatGPT plan" else "ChatGPT 方案"
        val opposite = if (english) "ChatGPT 方案" else "ChatGPT plan"
        val summary = "$prefix · $model"
        StudioHomePlanFixture.configure(app).use {
            withStudio(phone = phone) {
                // A narrow composer displays the engine and exposes the full selected model through
                // accessibility stateDescription. Wide mode displays the actual selected label.
                var observed = false
                val deadline = SystemClock.uptimeMillis() + 12_000
                while (!observed && SystemClock.uptimeMillis() < deadline) {
                    observed = if (phone) current().any { it.stateDescription?.toString() == summary }
                    else current().any { it.text?.toString()?.contains("Codex · $summary") == true }
                    if (!observed) SystemClock.sleep(80)
                }
                check(observed) { "Configured plan/model label missing: $summary (width=$width)" }
                assertFalse(current().any {
                    it.text?.toString()?.contains("$opposite · $model") == true ||
                        it.stateDescription?.toString()?.contains("$opposite · $model") == true
                })
                capture("home-plan-${if (english) "en" else "zh"}")
                // No click on Send, settings, the model selector or an external provider.
            }
        }
    }
}
