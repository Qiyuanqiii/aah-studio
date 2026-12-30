package dev.aah

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.StudioPublicWorkRecordFixture.ISOLATED_REPLY
import dev.aah.lab.R
import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Standalone resource tests use real Android locales. When the app-language host is present,
 * exercise a different private presentation locale against the unchanged real Activity.
 */
@RunWith(AndroidJUnit4::class)
class StudioLocalizedCallbacksDeviceTest : StudioUiFixture() {
    @Test fun templateLoadErrorFollowsPresentationLanguageNotActivityResources() {
        // Selected only by the runner after the isolated history seeder passed.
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
            file.writeBytes(malformed)
            withStudio(phone = true) {
                // The composer library and message-template editor use the same asynchronous loader.
                // The compact phone composer has a direct prompt-library icon.
                click("提示词收藏夹")
                find(expectedUiError)
                assertFalse(current().any { it.matches(expectedHostError) })
                // Switching the presentation language must not mutate the real Activity resources.
                assertEquals(expectedHostError, app.getString(R.string.studio_template_read_error))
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
