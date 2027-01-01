package dev.aah

import android.app.LocaleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.aah.StudioPublicWorkRecordFixture.ISOLATED
import dev.aah.StudioPublicWorkRecordFixture.ISOLATED_REPLY
import dev.aah.lab.R
import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.AssumptionViolatedException
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Standalone resource tests use real Android locales. When the app-language host is present,
 * exercise a different private presentation locale against the unchanged real Activity.
 */
@RunWith(AndroidJUnit4::class)
class StudioLocalizedCallbacksDeviceTest : StudioUiFixture() {
    private fun requireCallbackFixture(flags: Bundle) {
        assumeTrue(flags.getString("studioCallbackFixture") == "true")
    }

    // Ordinary instrumentation discovery must never enter the destructive isolated fixture.
    @Test fun callbackFixtureRequiresExplicitOptIn() {
        assertThrows(AssumptionViolatedException::class.java) { requireCallbackFixture(Bundle()) }
        assertThrows(AssumptionViolatedException::class.java) {
            requireCallbackFixture(Bundle().apply { putString("studioCallbackFixture", "false") })
        }
        requireCallbackFixture(Bundle().apply { putString("studioCallbackFixture", "true") })
    }

    private fun resumedActivityError(): String? {
        var error: String? = null
        instrumentation.runOnMainSync {
            error = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().singleOrNull()?.getString(R.string.studio_template_read_error)
        }
        return error
    }

    private fun verifyMixedNativeSelection(uiChinese: Boolean, composerLabel: String) {
        val tasks = StudioPublicWorkRecordFixture.taskIdentitySnapshot(app)
        check(tasks.isNotEmpty())
        check(Build.VERSION.SDK_INT >= 33) // This dedicated device journey runs on Android 15.
        val localeManager = app.getSystemService(LocaleManager::class.java)
        val hostBefore = localeManager.applicationLocales.toLanguageTags()
        val systemBefore = localeManager.systemLocales.toLanguageTags()
        val activityError = app.getString(R.string.studio_template_read_error)
        fun assertHostUnchanged() {
            assertEquals(hostBefore, localeManager.applicationLocales.toLanguageTags())
            assertEquals(systemBefore, localeManager.systemLocales.toLanguageTags())
            assertEquals(activityError, resumedActivityError())
        }
        fun label(zh: String, en: String) = if (uiChinese) zh else en
        val expected = setOf(label("复制", "Copy"), label("分享", "Share"), label("全选", "Select all"),
            label("引用所选文字", "Quote selection"))
        val forbidden = setOf(label("Copy", "复制"), label("Share", "分享"), label("Select all", "全选"),
            label("Quote selection", "引用所选文字"))
        val quoteLabel = label("引用所选文字", "Quote selection")
        val draft = "Offline native toolbar fixture. Do not send."
        val remove = label("移除引用", "Remove quote")
        val title = label("引用片段 · AAH", "Quoted selection · AAH")
        val suffix = if (uiChinese) "zh" else "en"
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        val sentinel = "AAH synthetic clipboard fixture"
        // Access only the freshly seeded synthetic clipboard in the opted-in disposable emulator.
        fun clipboardText(): String? {
            var value: String? = null
            instrumentation.runOnMainSync {
                value = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
            }
            return value
        }
        withStudio(phone = true, composerDescription = composerLabel) {
            assertHostUnchanged()
            click(label("历史对话", "Conversation history"))
            click(ISOLATED)
            find(ISOLATED_REPLY)
            fun editDraft(text: String) {
                val field = requireNotNull(find(composerLabel) { it.control()?.isEditable == true }.control())
                assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }))
            }
            editDraft(draft)
            find(draft)
            val gesture = StudioSelectionGesture(instrumentation)
            if (gesture.keyboardVisible(ISOLATED_REPLY)) back()
            var copiedPart: String? = null
            try {
                instrumentation.runOnMainSync { clipboard.setPrimaryClip(ClipData.newPlainText("Synthetic fixture", sentinel)) }
                val part = gesture.selectAndDrag(ISOLATED_REPLY)
                copiedPart = part
                gesture.assertToolbarLanguage(expected, forbidden) { capture("mixed-native-toolbar-$suffix") }
                // Exercise the native Copy action with real touch and exact observed selection.
                gesture.copyThroughVisibleToolbar(label("复制", "Copy"))
                val deadline = SystemClock.uptimeMillis() + 8_000
                while (SystemClock.uptimeMillis() < deadline && clipboardText() != part) SystemClock.sleep(90)
                assertEquals("Native Copy must put only the selected synthetic fragment on the clipboard", part, clipboardText())
                find(draft)
                assertEquals(tasks, StudioPublicWorkRecordFixture.taskIdentitySnapshot(app))
                awaitQuoteRemoved(composerLabel, remove)

                // Exercise the native Select all action too. The actual Share item is asserted
                // visible and localized above; do not open a sharesheet or send anything in CI.
                gesture.selectAllByTouch(ISOLATED_REPLY, label("全选", "Select all"))
                back()
                find(ISOLATED_REPLY)
                find(draft)

                val selected = gesture.selectAndDrag(ISOLATED_REPLY)
                gesture.quoteThroughVisibleToolbar(quoteLabel) {
                    capture("mixed-native-quote-$suffix")
                }
                find(title)
                find(selected)
                find(draft)
                assertEquals(tasks, StudioPublicWorkRecordFixture.taskIdentitySnapshot(app))
                removeQuote(composerLabel, remove, title)
                find(draft)
                assertEquals(tasks, StudioPublicWorkRecordFixture.taskIdentitySnapshot(app))
                assertHostUnchanged()
                capture("mixed-quote-removed-$suffix")
            } finally {
                // Never clear an unrelated clip: this fixture only owns the sentinel or fragment.
                if (clipboardText()?.let { it == sentinel || it == copiedPart } == true)
                    instrumentation.runOnMainSync { clipboard.clearPrimaryClip() }
            }
            // Clear the synthetic draft only after a successful journey. Preserve a failing
            // screen and its draft for the ordinary failure-screenshot path.
            editDraft("")
            find(label("输入开发需求", "What would you like to build?"))
        }
    }

    @Test fun templateLoadErrorFollowsPresentationLanguageNotActivityResources() {
        // Normal Android test discovery is read-only and skips the opt-in fixture before any access.
        // A dedicated CI invocation must pass this gate and all hard prerequisites below.
        requireCallbackFixture(args)
        check(args.getString("studioUi") == "true" && args.getString("studioSaveFixture") == "true")
        check(app.resources.configuration.screenWidthDp in 320..599)
        val hostTag = args.getString("studioSurfaceLocale")
        check(hostTag == "en-US" || hostTag == "zh-CN")
        val hostEnglish = hostTag == "en-US"
        val englishError = "Could not read prompts. Close and try again. The original file is unchanged."
        val chineseError = "无法读取提示词，请关闭后重试。原文件已保留。"
        val expectedHostError = if (hostEnglish) englishError else chineseError
        val expectedUiError = if (hostEnglish) chineseError else englishError
        assertEquals(expectedHostError, app.getString(R.string.studio_template_read_error))

        val prefs = app.getSharedPreferences("studio-ui-language", Context.MODE_PRIVATE)
        check(prefs.all.isEmpty()) { "Refusing to overwrite existing private language preferences" }
        val file = File(app.noBackupFilesDir, "studio-prompts.json")
        val original = file.readBytes()
        val fixture = JSONArray(original.decodeToString())
        // Refuse to corrupt anything except the exact two records from our guarded synthetic seeder.
        check(fixture.length() == 2 &&
            fixture.getJSONObject(0).getString("body") == ISOLATED_REPLY &&
            fixture.getJSONObject(1).getString("id") == "fixture-old" &&
            fixture.getJSONObject(1).getString("body") == "Keep this")
        val malformed = "{not a valid prompt library".encodeToByteArray()
        try {
            assertTrue(prefs.edit().putString("choice", if (hostEnglish) "zh-Hans" else "en").commit())
            // Here the private presentation language is deliberately opposite the Activity.
            val composerLabel = if (hostEnglish) "任务指令" else "Task instructions"
            verifyMixedNativeSelection(hostEnglish, composerLabel)

            assertArrayEquals(original, file.readBytes())
            fixture.getJSONObject(0).put("title", "x".repeat(257))
            val mixed = fixture.toString().encodeToByteArray()
            file.writeBytes(mixed)
            withStudio(phone = true, composerDescription = composerLabel) {
                click(if (hostEnglish) "提示词收藏夹" else "Prompt library")
                click(if (hostEnglish) "导入导出" else "Import & export")
                find("0 / 1")
                click(if (hostEnglish) "全选可导出项" else "Select all eligible")
                find("1 / 1")
                assertTrue(radio("Keep this").chosen())
                val blocked = radio(if (hostEnglish) "标题不能为空，且最多为 256 个 UTF-16 单元。"
                    else "The title cannot be blank or exceed 256 UTF-16 units.")
                assertFalse(blocked.isEnabled)
                assertFalse(blocked.chosen())
                capture("mixed-prompt-transfer-${if (hostEnglish) "zh" else "en"}")
            }
            assertArrayEquals(mixed, file.readBytes())

            file.writeBytes(malformed)
            withStudio(phone = true, composerDescription = composerLabel) {
                assertEquals("The resumed Activity must retain the host language", expectedHostError, resumedActivityError())
                // The composer library and message-template editor use the same asynchronous loader.
                // The compact phone composer has a direct prompt-library icon.
                click(if (hostEnglish) "提示词收藏夹" else "Prompt library")
                find(expectedUiError)
                assertFalse(current().any { it.matches(expectedHostError) })
                // Switching the presentation language must not mutate the real Activity resources.
                assertEquals(expectedHostError, app.getString(R.string.studio_template_read_error))
                assertEquals("The resumed Activity must retain the host language", expectedHostError, resumedActivityError())
                capture("callback-locale-${if (hostEnglish) "zh" else "en"}")
                assertArrayEquals(malformed, file.readBytes())
            }
        } finally {
            file.writeBytes(original)
            assertTrue(prefs.edit().remove("choice").commit())
        }
        assertArrayEquals(original, file.readBytes())
    }
}
