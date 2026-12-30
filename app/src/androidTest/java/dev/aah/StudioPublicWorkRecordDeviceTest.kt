package dev.aah

import dev.aah.lab.R
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.StudioPublicWorkRecordFixture.ARCHIVED
import dev.aah.StudioPublicWorkRecordFixture.FIRST
import dev.aah.StudioPublicWorkRecordFixture.REPLY
import dev.aah.StudioPublicWorkRecordFixture.SECRET
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run on a fresh, Chinese-language phone emulator with studioUi and studioPublicWork enabled. */
@RunWith(AndroidJUnit4::class)
class StudioPublicWorkRecordDeviceTest : StudioUiFixture() {
    @Test fun foldedRecordReopensFromDiskWithoutCrossingConversationsOrLeakingPayloads() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioPublicWork") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp in 320..599)
        val store = StudioPublicWorkRecordFixture.create(app)
        val durable = store.readText()
        assertFalse(durable.contains(SECRET))
        val records = JSONObject(durable).getJSONArray("sessions")
        assertEquals(2, records.length())
        val stored = (0 until records.length()).map(records::getJSONObject).associateBy { it.getString("task") }
        val attempt = stored.getValue(FIRST).getJSONArray("publicWork").getJSONObject(0)
        assertEquals(setOf("attempt", "steps", "outcome"), attempt.keys().asSequence().toSet())
        assertEquals("CANCELLED", attempt.getString("outcome"))
        val steps = attempt.getJSONArray("steps")
        assertEquals(24, steps.length())
        assertEquals("READ_FILE", steps.getJSONObject(0).getString("kind"))
        assertEquals("GENERIC_TOOL", steps.getJSONObject(21).getString("kind"))
        assertEquals(2, steps.getJSONObject(22).getInt("tests"))
        assertEquals(1, steps.getJSONObject(22).getInt("failures"))
        assertEquals(listOf("PASSED", "FAILED", "UNCONFIRMED"),
            (21 until steps.length()).map { steps.getJSONObject(it).getString("state") })

        withStudio(phone = true) {
            openSaved(FIRST)
            assertFirstExpanded()
            assertEarlierWorkInPlace()
            // Switch while the first record is still open: the next record starts folded.
            openSaved(ARCHIVED)
            scrollTo(REPLY)
            scrollTo("展开工作记录")
            assertFalse(current().any { it.matches("搜索工程") })
            click("展开工作记录")
            scrollTo("搜索工程")
            scrollTo("第 1 次执行 · 已保存最终答复")
            find(app.getString(R.string.studio_home_task_input)) // The conversation remains in the active window, not behind a dialog.
            assertFalse(current().any { it.matches("运行工程 JUnit") || it.matches("未确认结果") })
            assertNoPayload()
            scrollTo(REPLY)
            scrollTo("收起工作记录")
            click("收起工作记录")
            find("展开工作记录")
            assertFalse(current().any { it.matches("搜索工程") })
            scrollTo(REPLY)
        }
        // Recreate the activity and reselect from the durable conversation list, not an in-memory draft.
        withStudio(phone = true) {
            openSaved(FIRST)
            assertFirstExpanded()
            click(app.getString(R.string.studio_home_tasks))
            scrollTo(ARCHIVED)
            click(ARCHIVED)
            find(app.getString(R.string.studio_home_task_detail))
            scrollTo("展开工作记录")
            assertFalse(current().any { it.matches("调用工具") })
            click("展开工作记录")
            scrollTo("调用工具")
            scrollTo("构建 APK")
            assertFalse(current().any { it.matches("搜索工程") })
            assertNoPayload()
            scrollTo("回到对话")
            click("回到对话")
            scrollTo(REPLY)
            scrollTo("展开工作记录")
            click("展开工作记录")
            scrollTo("搜索工程")
            assertFalse(current().any { it.matches("构建 APK") })
        }
    }

    private fun openSaved(title: String) {
        click(app.getString(R.string.studio_chat_history))
        scrollTo(title)
        click(title)
        find(app.getString(R.string.studio_home_task_input))
        scrollTo("展开工作记录")
    }

    private fun assertFirstExpanded() {
        assertFalse("Details should initially be folded", current().any { it.matches("运行工程 JUnit") })
        click("展开工作记录")
        scrollTo("第 1 次执行 · 已取消")
        scrollTo("调用工具")
        scrollTo("运行工程 JUnit")
        scrollTo("JUnit · 2 项测试 · 1 项失败")
        scrollTo("失败")
        scrollTo("构建 APK")
        scrollTo("未确认结果")
        find(app.getString(R.string.studio_home_task_input))
        assertFalse(current().any { it.matches("搜索工程") })
        assertNoPayload()
    }

    private fun assertEarlierWorkInPlace() {
        assertFalse(current().any { it.matches("查看工程目录") })
        scrollTo("查看更早的步骤")
        click("查看更早的步骤")
        scrollTo("查看工程目录")
        scrollTo("读取工程文件")
        assertNoPayload()
        capture("work-earlier-in-conversation")
        scrollTo("查看较新的步骤")
        click("查看较新的步骤")
        scrollTo("构建 APK")
        scrollTo("未确认结果")
        find(app.getString(R.string.studio_home_task_input))
        assertNoPayload()
    }

    private fun assertNoPayload() {
        assertTrue(current().none { SECRET in it.text?.toString().orEmpty() ||
            SECRET in it.contentDescription?.toString().orEmpty() })
    }
}
