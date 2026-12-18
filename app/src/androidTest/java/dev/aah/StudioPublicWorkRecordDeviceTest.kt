package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.StudioPublicWorkRecordFixture.FIRST
import dev.aah.StudioPublicWorkRecordFixture.REPLY
import dev.aah.StudioPublicWorkRecordFixture.SECOND
import dev.aah.StudioPublicWorkRecordFixture.SECRET
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run on a fresh, Chinese-language phone emulator with studioUi and studioPublicWork enabled. */
@RunWith(AndroidJUnit4::class)
class StudioPublicWorkRecordDeviceTest : StudioUiFixture() {
    @Test fun foldedRecordReopensFromDiskWithoutCrossingConversationsOrLeakingPayloads() {
        check(args.getString("studioUi") == "true" && args.getString("studioPublicWork") == "true")
        check(app.resources.configuration.screenWidthDp in 320..599)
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
        assertEquals(listOf("PASSED", "FAILED", "UNCONFIRMED"),
            (0 until steps.length()).map { steps.getJSONObject(it).getString("state") })

        withStudio(phone = true) {
            openSaved(FIRST)
            assertFirstExpanded()
            // Switch while the first record is still open: the next record starts folded.
            openSaved(SECOND)
            scrollTo(REPLY)
            scrollTo("展开工作记录")
            assertFalse(current().any { it.matches("搜索工程") })
            click("展开工作记录")
            scrollTo("搜索工程")
            scrollTo("第 1 次执行 · 已保存最终答复")
            find("任务指令") // The conversation remains in the active window, not behind a dialog.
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
        }
    }

    private fun openSaved(title: String) {
        click("历史对话")
        scrollTo(title)
        click(title)
        find("任务指令")
        scrollTo("展开工作记录")
    }

    private fun assertFirstExpanded() {
        assertFalse("Details should initially be folded", current().any { it.matches("运行工程 JUnit") })
        click("展开工作记录")
        scrollTo("第 1 次执行 · 已取消")
        scrollTo("读取工程文件")
        scrollTo("运行工程 JUnit")
        scrollTo("失败")
        scrollTo("构建 APK")
        scrollTo("未确认结果")
        find("任务指令")
        assertFalse(current().any { it.matches("搜索工程") })
        assertNoPayload()
    }

    private fun assertNoPayload() {
        assertTrue(current().none { SECRET in it.text?.toString().orEmpty() ||
            SECRET in it.contentDescription?.toString().orEmpty() })
    }
}
