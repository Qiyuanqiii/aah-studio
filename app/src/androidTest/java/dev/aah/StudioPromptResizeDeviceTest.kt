package dev.aah

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.aah.lab.R
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StudioPromptResizeDeviceTest : StudioUiFixture() {
    private fun resumedActivity(): MainActivity {
        lateinit var host: MainActivity
        instrumentation.runOnMainSync {
            host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().single()
        }
        return host
    }

    @Test fun unsavedPromptSurvivesBothComposerLayouts() {
        assumeTrue(args.getString("studioUiEmpty") == "true" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        withStudio(phone = true) {
            val host = resumedActivity()
            val original = host.requestedOrientation
            fun request(orientation: Int) = instrumentation.runOnMainSync { host.requestedOrientation = orientation }

            click(app.getString(R.string.studio_home_prompts))
            click("新建")
            find("新建提示词")
            val title = app.getString(R.string.studio_template_title)
            val field = requireNotNull(find(title) { it.control()?.isEditable == true }.control())
            val draft = "Unsaved resize fixture"
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, draft)
            }))

            // Configuration can change before Compose publishes the resized editor to accessibility.
            fun editorWidth(wide: Boolean, resized: (Int) -> Boolean): Int {
                val orientation = if (wide) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                val bounds = settledBounds(draft) {
                    val config = host.resources.configuration
                    it.isEditable && it.isEnabled && config.orientation == orientation &&
                        (config.screenWidthDp >= 600) == wide && resized(it.bounds().width())
                }
                find("新建提示词")
                assertSame(host, resumedActivity())
                return bounds.width()
            }
            val portrait = editorWidth(wide = false) { true }
            try {
                request(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                val landscape = editorWidth(wide = true) { it > portrait }
                request(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                editorWidth(wide = false) { it < landscape }
                click(app.getString(R.string.studio_close))
                find(app.getString(R.string.studio_home_task_input))
            } finally {
                request(original)
            }
        }
    }
}
