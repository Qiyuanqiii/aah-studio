package dev.aah

import dev.aah.lab.R
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.StudioPublicWorkRecordFixture.ISOLATED
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in on a fresh isolated phone only. The fixture uses an offline, completed conversation. */
@RunWith(AndroidJUnit4::class)
class StudioReplyCodeDeviceTest : StudioUiFixture() {
    @Test fun fullScreenReturnsToTheFoldedBlockAndMessageActionsStillWork() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioReplyCode") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp in 360..420)
        val code = (1..1000).joinToString("\n") { "val example$it = $it" }
        StudioPublicWorkRecordFixture.createChronicle(app, "```kotlin\n$code\n```")
        withStudio(phone = true) {
            click(app.getString(R.string.studio_chat_history))
            click(ISOLATED)
            find(app.getString(R.string.studio_home_task_input))
            scrollTo("全屏查看代码")
            find("复制代码")
            click("全屏查看代码")
            find("退出全屏")
            find("保存代码")
            click("下一段代码")
            find("上一段代码")
            find("保存代码")
            click("自动换行")
            find("取消自动换行")
            back()
            find("全屏查看代码")
            find("取消自动换行")
            assertFalse(current().any { it.matches("上一段代码") || it.matches("退出全屏") || it.matches("保存代码") })
            click("全屏查看代码")
            find("退出全屏")
            assertFalse(current().any { it.matches("上一段代码") })
            click("退出全屏")
            val moreReply = app.getString(R.string.studio_message_more_reply)
            scrollTo(moreReply)
            click(moreReply)
            click(app.getString(R.string.studio_message_source))
            find(app.getString(R.string.studio_message_source))
            val raw = current().mapNotNull { it.text?.toString() }.first { it.startsWith("```kotlin\n") }
            val range = raw.indexOf("example1")
            val body = find(raw) { it.className == "android.widget.TextView" }
            assertTrue(body.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, android.os.Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, range)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, range + "example1".length)
            }))
            StudioSelectionGesture(instrumentation).quoteThroughAccessibility(raw)
            find("example1")
            click(app.getString(R.string.studio_quote_remove))
            val moreSelf = app.getString(R.string.studio_message_more_self)
            scrollTo(moreSelf)
            click(moreSelf)
            find(app.getString(R.string.studio_message_copy))
            click(app.getString(R.string.studio_message_quote))
            find(app.getString(R.string.studio_quote_remove))
            click(app.getString(R.string.studio_quote_remove))
            assertFalse(current().any { it.matches(app.getString(R.string.studio_quote_remove)) })
        }
    }
}
