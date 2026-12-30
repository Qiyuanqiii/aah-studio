package dev.aah

import dev.aah.lab.R

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in with studioUi and studioUiEmpty on a fresh, isolated emulator. */
@RunWith(AndroidJUnit4::class)
class StudioTaskListDeviceTest : StudioUiFixture() {
    private val first = "第一条测试任务"
    private val second = "第二条测试任务：切换窄屏和宽屏时保留可用的任务标题与列表位置"

    private fun row(label: String, selected: Boolean) = settledBounds(label) { it.chosen() == selected }

    @Test fun completedTasksKeepTheirSelectionAndPosition() {
        assumeTrue(args.getString("studioUiEmpty") == "true")
        val config = app.resources.configuration
        // Wide enough for the permanent rail and a 744 dp list/detail workspace, or a phone.
        val phone = config.screenWidthDp < 600
        assumeTrue(phone || config.screenWidthDp >= 1080)
        assumeTrue(config.screenHeightDp >= 520)
        withStudio {
            StudioTaskListFixture.show(app, first, second).use {
                click(app.getString(R.string.studio_home_tasks))
                target("已结束", selected = true)
                val firstRow = row(first, selected = !phone)
                val before = row(second, selected = false)
                assertFalse(Rect.intersects(firstRow, before))
                assertTrue(before.height() + 1 >= 48 * app.resources.displayMetrics.density)
                capture("task-list")
                click(second)
                find("fixture-2")
                if (phone) {
                    find(app.getString(R.string.studio_home_task_detail))
                    click("返回")
                    target("已结束", selected = true)
                    assertEquals(before, row(second, selected = false))
                } else {
                    assertEquals(before, row(second, selected = true))
                    row(first, selected = false)
                    // A selected Compose tab can omit ACTION_CLICK while it remains tappable.
                    tap("已结束")
                    assertEquals(before, row(second, selected = true))
                    find("fixture-2")
                    click(first)
                    find("fixture-1")
                    row(first, selected = true)
                    assertEquals(before, row(second, selected = false))
                }
            }
        }
    }
}
