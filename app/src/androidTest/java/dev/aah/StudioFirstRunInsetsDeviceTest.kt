package dev.aah

import android.graphics.Rect
import android.view.WindowInsets
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs the real narrow-screen intro, without opening the system picker or starting a build. */
@RunWith(AndroidJUnit4::class)
class StudioFirstRunInsetsDeviceTest : StudioUiFixture() {
    @Test fun titleAndChooseActionAreInsideTheVisibleSystemSafeArea() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioFirstRunInsets") == "true")
        instrumentation.setInTouchMode(true)
        ActivityScenario.launch(MainActivity::class.java).use { host ->
            var title: String? = null
            var choose: String? = null
            host.onActivity { activity ->
                assertTrue("The explicit test must use the narrow layout", activity.resources.configuration.screenWidthDp < 600)
                fun text(name: String) =
                    activity.getString(activity.resources.getIdentifier(name, "string", activity.packageName))
                title = text("studio_first_run_title")
                choose = text("studio_first_run_choose")
            }
            click("工程")
            tap(checkNotNull(title))
            val heading = find(checkNotNull(title)) { it.isHeading }.bounds()
            val action = target(checkNotNull(choose))
            var safe: Rect? = null
            host.onActivity { activity ->
                val metrics = activity.windowManager.currentWindowMetrics
                val bars = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(bars)
                assertTrue("Device must report actual system bars: " + insets, insets.top > 0 && insets.bottom > 0)
                safe = Rect(metrics.bounds).apply {
                    left += insets.left; top += insets.top; right -= insets.right; bottom -= insets.bottom
                }
            }
            val safeArea = checkNotNull(safe)
            assertTrue("Title " + heading + " covers system chrome " + safeArea, safeArea.contains(heading))
            assertTrue("Choose control " + action + " covers system chrome " + safeArea, safeArea.contains(action))
            assertTrue("Title overlaps chooser", !Rect.intersects(heading, action))
            capture("first-run-interactive-window-safe-area")
        }
    }
}
