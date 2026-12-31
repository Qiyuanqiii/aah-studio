package dev.aah

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.aah.lab.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StudioTaskTabResizeDeviceTest : StudioUiFixture() {
    private fun resumedActivity(): MainActivity {
        lateinit var host: MainActivity
        instrumentation.runOnMainSync {
            host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().single()
        }
        return host
    }

    @Test fun selectedTaskGroupSurvivesBothLayoutsUntilThePanelCloses() {
        assumeTrue(args.getString("studioUiEmpty") == "true")
        assumeTrue(args.getString("studioCiProfile")?.matches(Regex("phone-[a-f0-9]{8}")) == true)
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        withStudio(phone = true) {
            val host = resumedActivity()
            val original = host.requestedOrientation
            fun request(orientation: Int) = instrumentation.runOnMainSync { host.requestedOrientation = orientation }
            val tasks = app.getString(R.string.studio_home_tasks)
            fun openTasks() {
                click(tasks)
                find("暂无执行中的任务")
                target("执行中", selected = true)
            }

            // The configuration can change before Compose moves the trailing header action.
            fun pendingGroup(wide: Boolean, resized: (Int) -> Boolean): Int {
                val orientation = if (wide) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                val header = settledBounds("预算") {
                    val config = host.resources.configuration
                    config.orientation == orientation && (config.screenWidthDp >= 600) == wide &&
                        resized(it.bounds().right)
                }
                assertSame(host, resumedActivity())
                find("暂无待处理任务")
                target("等我处理", selected = true)
                assertFalse(current().any { it.matches("执行中") && it.control()?.isSelected == true })
                return header.right
            }

            openTasks()
            click("等我处理")
            val portrait = pendingGroup(wide = false) { true }
            try {
                request(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                val landscape = pendingGroup(wide = true) { it > portrait }
                request(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                pendingGroup(wide = false) { it < landscape }
                back()
                settledBounds(app.getString(R.string.studio_home_task_input)) { it.isEditable }
                openTasks()
            } finally {
                request(original)
            }
        }
    }
}
