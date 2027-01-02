package dev.aah

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.LocaleManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.StudioPublicWorkRecordFixture.ISOLATED
import dev.aah.lab.R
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
        // Studio can override the host Activity's language without changing app.resources.
        val tags = listOfNotNull(
            app.getSharedPreferences("studio-ui-language", Context.MODE_PRIVATE).all["choice"] as? String,
            LocaleManagerCompat.getApplicationLocales(app).toLanguageTags(),
            LocaleManagerCompat.getSystemLocales(app).toLanguageTags(),
        ).filter { it.isNotEmpty() }.joinToString(",")
        val labels = StudioUiLocaleFixture.follow(app, tags)
        val composer = labels.getString(R.string.studio_home_task_input)
        val expand = labels.getString(R.string.studio_reply_code_expand)
        val fullscreen = labels.getString(R.string.studio_reply_code_fullscreen)
        val exit = labels.getString(R.string.studio_reply_code_exit_fullscreen)
        val save = labels.getString(R.string.studio_reply_code_save)
        val previous = labels.getString(R.string.studio_reply_code_previous)
        val unwrap = labels.getString(R.string.studio_reply_code_unwrap)
        withStudio(phone = true, composerDescription = composer) {
            click(labels.getString(R.string.studio_chat_history))
            click(ISOLATED)
            find(composer)
            scrollTo(fullscreen)
            find(expand)
            find(labels.getString(R.string.studio_reply_code_copy))
            click(fullscreen)
            find(exit)
            find(save)
            click(labels.getString(R.string.studio_reply_code_next))
            find(previous)
            find(save)
            click(labels.getString(R.string.studio_reply_code_wrap))
            find(unwrap)
            back()
            find(fullscreen)
            find(expand)
            find(unwrap)
            assertFalse(current().any { it.matches(previous) || it.matches(exit) || it.matches(save) })
            click(fullscreen)
            find(exit)
            assertFalse(current().any { it.matches(previous) })
            click(exit)
            val moreReply = labels.getString(R.string.studio_message_more_reply)
            scrollTo(moreReply)
            click(moreReply)
            click(labels.getString(R.string.studio_message_source))
            find(labels.getString(R.string.studio_message_source))
            val raw = current().mapNotNull { it.text?.toString() }.first { it.startsWith("```kotlin\n") }
            val range = raw.indexOf("example1")
            val body = find(raw) { it.className == "android.widget.TextView" }
            assertTrue(body.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, android.os.Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, range)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, range + "example1".length)
            }))
            StudioSelectionGesture(instrumentation).quoteThroughAccessibility(raw)
            find("example1")
            val removeQuote = labels.getString(R.string.studio_quote_remove)
            click(removeQuote)
            val moreSelf = labels.getString(R.string.studio_message_more_self)
            scrollTo(moreSelf)
            click(moreSelf)
            find(labels.getString(R.string.studio_message_copy))
            click(labels.getString(R.string.studio_message_quote))
            find(removeQuote)
            click(removeQuote)
            assertFalse(current().any { it.matches(removeQuote) })
        }
    }
}
