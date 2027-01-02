package dev.aah

import android.app.LocaleManager
import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.aah.lab.R
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StudioUiLanguageDeviceTest : StudioUiFixture() {
    private fun host(): MainActivity {
        lateinit var result: MainActivity
        instrumentation.runOnMainSync {
            result = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().single()
        }
        return result
    }

    private fun systemLocales(): LocaleList = if (Build.VERSION.SDK_INT >= 33) {
        app.getSystemService(LocaleManager::class.java).systemLocales
    } else Resources.getSystem().configuration.locales

    private fun openLanguage(title: String, chinese: Boolean) {
        val navigation = if (chinese) "打开导航" else "Open navigation"
        if (current().any { it.matches(navigation) }) click(navigation)
        click(if (chinese) "设置" else "Settings")
        scrollTo(title)
        click(title)
    }

    @Test fun switchingLanguageKeepsTheDraftAndRestoresTheDeviceDefault() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioUiEmpty") == "true")
        val prefs = app.getSharedPreferences("studio-ui-language", Context.MODE_PRIVATE)
        require(!prefs.contains("choice")) { "Use a fresh emulator without an existing language override" }
        val device = systemLocales()
        val osChoice = if (Build.VERSION.SDK_INT >= 33) app.getSystemService(LocaleManager::class.java).applicationLocales
            else LocaleList.getEmptyLocaleList()
        val preferred = listOf(osChoice, device).flatMap { list -> (0 until list.size()).map { list[it].language } }
        val followsChinese = preferred.firstOrNull { it == "zh" || it == "en" } == "zh"
        val follow = if (followsChinese) "跟随系统" else "Follow system"
        val systemTitle = if (followsChinese) "应用语言" else "App language"
        val draft = "草稿 / unsent: language smoke check"
        try {
            // Android resource matching itself must agree, including the unsupported-device fallback.
            for ((tags, chinese) in mapOf("zh-TW,en-US" to true, "ja-JP,zh-CN,en-US" to true,
                    "en-GB,zh-CN" to false, "ja-JP,ar" to false)) {
                val res = StudioUiLocaleFixture.follow(app, tags)
                assertEquals(tags, if (chinese) "设置" else "Settings", res.getString(R.string.studio_settings_title))
                assertEquals(tags, if (chinese) "全屏查看代码" else "View code in full screen",
                    res.getString(R.string.studio_reply_code_fullscreen))
                val lines = R.plurals.studio_reply_code_lines
                assertEquals(tags, if (chinese) "1 行" else "1 line", res.getQuantityString(lines, 1, 1))
                assertEquals(tags, if (chinese) "2 行" else "2 lines", res.getQuantityString(lines, 2, 2))
                assertEquals(app.resources.configuration.screenWidthDp, res.configuration.screenWidthDp)
            }
            val composerLabel = if (followsChinese) "任务指令" else "Task instructions"
            withStudio(phone = true, composerDescription = composerLabel) {
                val originalInstance = host()
                find(if (followsChinese) "连接模型后发送" else "Connect a model to send") { it.control()?.isEnabled == false }
                val editor = requireNotNull(find(composerLabel) { it.control()?.isEditable == true }.control())
                assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, draft)
                }))
                find(draft)
                openLanguage(systemTitle, followsChinese)
                assertTrue(radio(follow).chosen())
                selectRadio("简体中文")
                find("应用语言")
                assertFalse(radio("跟随系统").chosen())
                capture("language-zh")
                selectRadio("English")
                find("App language")
                assertFalse(radio("Follow system").chosen())
                capture("language-en")
                assertSame("A locale edit must not recreate the task-owning Activity", originalInstance, host())
                assertEquals(device, systemLocales())
                click("Close settings")
                find(draft)
            }
            // A newly launched Activity must read storage, not reuse only the old composition state.
            withStudio(phone = true, composerDescription = "Task instructions") {
                find(draft)
                openLanguage("App language", false)
                assertTrue(radio("English").chosen())
                val restoredActivity = host()
                click("Follow system")
                find(systemTitle)
                // English -> Follow system on an English device retains the same title.
                // ACTION_CLICK completes before Compose republishes radio semantics; querying
                // the already-visible title alone does not wait for the new selection.
                find(follow) { it.radioControl()?.chosen() == true && !prefs.contains("choice") }
                assertTrue(radio(follow).chosen())
                assertFalse(prefs.contains("choice"))
                assertSame(restoredActivity, host())
                if (Build.VERSION.SDK_INT >= 33) {
                    // An actual system-managed app locale change, scoped to this disposable app.
                    // Do not change the device globally or depend on its default being English.
                    val manager = app.getSystemService(LocaleManager::class.java)
                    try {
                        manager.applicationLocales = LocaleList.forLanguageTags("zh-CN,en-US")
                        find("应用语言")
                        find("跟随系统") { it.radioControl()?.chosen() == true }
                        assertSame(restoredActivity, host())
                        manager.applicationLocales = LocaleList.forLanguageTags("en-GB")
                        find("App language")
                        find("Follow system") { it.radioControl()?.chosen() == true }
                        assertSame(restoredActivity, host())
                    } finally {
                        manager.applicationLocales = osChoice
                    }
                    find(systemTitle)
                    find(follow) { it.radioControl()?.chosen() == true }
                    assertEquals(device, systemLocales())
                }
                click(if (followsChinese) "关闭设置" else "Close settings")
                find(draft)
                click(if (followsChinese) "添加附件" else "Add attachment")
                click(if (followsChinese) "清空草稿" else "Clear draft")
                find(if (followsChinese) "已清空草稿" else "Draft cleared")
            }
        } finally {
            assertTrue(prefs.edit().remove("choice").commit())
        }
    }
}
