package dev.aah

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** No model credentials, project storage changes or system-language changes. Uses an isolated test profile. */
class StudioCoreLanguageDeviceTest : StudioUiFixture() {
    @Test fun permanentSidebarDoesNotLetAnOpenWorksPageRecreateTheActivity() {
        assumeTrue(args.getString("studioCoreLocale") == "true" && app.resources.configuration.screenWidthDp >= 820)
        val prefs = app.getSharedPreferences("studio-ui", 0)
        val prior = prefs.getString("language", null)
        assertTrue(prefs.edit().remove("language").commit())
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                click("作品")
                click("设置")
                scrollTo("界面语言")
                click("界面语言")
                find("请完成当前任务或操作，并关闭作品库后再切换界面语言。")
                find("English") { it.control()?.isEnabled == false }
                scenario.onActivity { assertEquals("zh-CN", it.resources.configuration.locales[0].toLanguageTag()) }
            }
        } finally { assertTrue(prefs.edit().putString("language", prior).commit()) }
    }

    @Test fun languageSwitchRecreatesUiWithoutLosingTheDraftOrChangingSystemLanguage() {
        assumeTrue(args.getString("studioCoreLocale") == "true")
        val prefs = app.getSharedPreferences("studio-ui", 0)
        val prior = prefs.getString("language", null)
        val systemLocales = app.resources.configuration.locales.toLanguageTags()
        assertTrue(prefs.edit().remove("language").commit())
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val draft = "Local draft that must not change"
                fun assertLocale(tag: String) {
                    scenario.onActivity { assertEquals(tag, it.resources.configuration.locales[0].toLanguageTag()) }
                    assertEquals(systemLocales, app.resources.configuration.locales.toLanguageTags())
                }
                assertLocale("zh-CN")
                assertWorkspaceHeaderBelowStatusBar(scenario, "私有工作区")
                setInstruction("任务指令", draft)
                assertEquals(draft, editableInstruction("任务指令", draft).text?.toString())
                click("设置")
                scrollTo("界面语言")
                click("界面语言")
                click("English")
                find("Close")
                assertLocale("en-US")
                click("Close")
                assertEquals(draft, editableInstruction("Task instruction", draft).text?.toString())
                setInstruction("Task instruction", "")
                val visiblePrompt = "Enter a development task"
                find(visiblePrompt) { it.isVisibleToUser && it.text?.toString() == visiblePrompt }
                find("Recent output, cache hits and context: no model usage yet") { it.isVisibleToUser }
                assertWorkspaceHeaderBelowStatusBar(scenario, "Private workspace")
                capture("core-i18n-english-placeholder")
                setInstruction("Task instruction", draft)
                assertRotationKeepsLocaleAndUpdatesLayout(scenario)
                assertEquals(draft, editableInstruction("Task instruction", draft).text?.toString())
                click("Settings")
                scrollTo("App language")
                click("App language")
                click("简体中文")
                find("关闭")
                assertLocale("zh-CN")
                click("关闭")
                assertEquals(draft, editableInstruction("任务指令", draft).text?.toString())
            }
        } finally {
            assertTrue(prefs.edit().putString("language", prior).commit())
        }
    }

    private fun assertWorkspaceHeaderBelowStatusBar(scenario: ActivityScenario<MainActivity>, title: String) {
        var safeTop = 0
        scenario.onActivity { activity ->
            val bars = WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
            val metrics = activity.windowManager.currentWindowMetrics
            val top = maxOf(metrics.windowInsets.getInsetsIgnoringVisibility(bars).top,
                activity.window.decorView.rootWindowInsets?.getInsetsIgnoringVisibility(bars)?.top ?: 0)
            assertTrue("The narrow fixture must observe a real status bar", top > 0)
            safeTop = metrics.bounds.top + top
        }
        val titleNode = find(title) { it.isVisibleToUser && it.text?.toString() == title }
        assertTrue("Workspace title intersects system status/cutout area: " + titleNode.bounds() + ", safe y=" + safeTop,
            titleNode.bounds().top >= safeTop)
        val settingsLabel = if (title == "Private workspace") "Settings" else "设置"
        val settings = target(settingsLabel)
        assertTrue("Settings touches the system status/cutout area: " + settings + ", safe y=" + safeTop,
            settings.top >= safeTop)
    }

    private fun setInstruction(label: String, value: String) {
        assertTrue(editableInstruction(label).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }))
    }

    private fun editableInstruction(label: String, expected: String? = null): AccessibilityNodeInfo {
        // API 30 Compose can expose contentDescription on a child of the actual editor.
        val labelled = find(label) { node ->
            val control = node.control()
            control?.isEditable == true && control.isEnabled &&
                (expected == null || control.text?.toString() == expected)
        }
        return requireNotNull(labelled.control()).also { check(it.isEditable && it.isEnabled) }
    }

    private fun assertRotationKeepsLocaleAndUpdatesLayout(scenario: ActivityScenario<MainActivity>) {
        var originalRequest = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        var originalOrientation = Configuration.ORIENTATION_UNDEFINED
        var originalWidth = 0
        scenario.onActivity { activity ->
            originalRequest = activity.requestedOrientation
            originalOrientation = activity.resources.configuration.orientation
            originalWidth = activity.resources.configuration.screenWidthDp
            activity.requestedOrientation = if (originalOrientation == Configuration.ORIENTATION_LANDSCAPE) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        try {
            assertTrue("Rotation must update the activity layout without resetting its language",
                awaitDisplayLayout(scenario, "en-US") { config ->
                    config.orientation != Configuration.ORIENTATION_UNDEFINED &&
                        config.orientation != originalOrientation && config.screenWidthDp != originalWidth
                })
        } finally {
            scenario.onActivity { it.requestedOrientation = originalRequest }
            assertTrue("Original test activity orientation was not restored",
                awaitDisplayLayout(scenario, "en-US") { it.orientation == originalOrientation })
        }
    }

    private fun awaitDisplayLayout(
        scenario: ActivityScenario<MainActivity>, tag: String, matches: (Configuration) -> Boolean,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + 20_000L
        do {
            var updated = false
            scenario.onActivity {
                val configuration = it.resources.configuration
                updated = configuration.locales[0].toLanguageTag() == tag && matches(configuration)
            }
            if (updated) return true
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        return false
    }
}
