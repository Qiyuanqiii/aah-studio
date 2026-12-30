package dev.aah

import android.content.Context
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
        withStudio(phone = true, composerDescription = composerLabel) {
            click(if (uiChinese) "历史对话" else "Conversation history")
            click(ISOLATED)
            find(ISOLATED_REPLY)
            val gesture = StudioSelectionGesture(instrumentation)
            if (gesture.keyboardVisible(ISOLATED_REPLY)) back()
            val part = gesture.selectAndDrag(ISOLATED_REPLY)
            // Copy/Share and the overflow menu are the OS's. Only AAH's added action takes
            // its caption from the private Compose locale, while the real TextView owns selection.
            gesture.quoteThroughVisibleToolbar(if (uiChinese) "引用所选文字" else "Quote selection") {
                capture("mixed-native-quote-" + if (uiChinese) "zh" else "en")
            }
            val title = if (uiChinese) "引用片段 · AAH" else "Quoted selection · AAH"
            find(title)
            find(part)
            removeQuote(composerLabel, if (uiChinese) "移除引用" else "Remove quote", title)
            find(ISOLATED_REPLY)
            assertEquals(tasks, StudioPublicWorkRecordFixture.taskIdentitySnapshot(app))
            capture("mixed-quote-removed-" + if (uiChinese) "zh" else "en")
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
