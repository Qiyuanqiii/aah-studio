package dev.aah

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.ModelVault
import dev.aah.lab.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Requires a fresh, network-disabled emulator profile. The fixture never sends a task. */
@RunWith(AndroidJUnit4::class)
class StudioProviderSummarySettingsDeviceTest : StudioUiFixture() {
    @Test fun supportedConnectionRequiresExplicitOptInAndCanDisableAgain() = withStudio(phone = true) {
        check(args.getString("studioSummary") == "true")
        val vault = ModelVault(app)
        assertNull("Use an empty QA profile without credentials", vault.load())
        chooseKotlinEngine()
        val label = app.getString(R.string.studio_provider_summary_enable)
        openModel()
        edit("Base URL", "https://api.openai.com/v1")
        edit(app.getString(R.string.studio_settings_model_name), "gpt-6.3-astra")
        edit("API Key", "synthetic-ui-fixture-no-provider-key")
        fun selected() = find(label) { it.control()?.isCheckable == true }.control()?.chosen() == true
        scrollTo(label)
        assertFalse(selected())
        click(label)
        find(label) { it.control()?.chosen() == true }
        save()

        assertEquals("gpt-6.3-astra", vault.load()?.model)
        openModel()
        scrollTo(label)
        assertTrue(selected())
        click(label)
        find(label) { it.control()?.chosen() == false }
        save()
        openModel()
        scrollTo(label)
        assertFalse(selected())
        click(app.getString(R.string.studio_settings_close))
        find("任务指令")
    }

    private fun chooseKotlinEngine() {
        click("设置")
        val enginePage = app.getString(R.string.studio_settings_engine)
        scrollTo(enginePage)
        click(enginePage)
        if (!radio("AAH").chosen()) selectRadio("AAH")
        click(app.getString(R.string.studio_settings_close))
        find("任务指令")
    }

    private fun openModel() {
        if (current().any { it.matches("打开导航") }) click("打开导航")
        click("设置")
        val modelPage = app.getString(R.string.studio_settings_model)
        scrollTo(modelPage)
        click(modelPage)
        find("Base URL")
    }

    private fun save() {
        val saveModel = app.getString(R.string.studio_settings_save_model)
        scrollTo(saveModel)
        click(saveModel)
        find("任务指令")
    }

    private fun edit(label: String, value: String) {
        val row = find(label) { it.control()?.isEditable == true }.control()
        assertTrue(row?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }) == true)
    }
}
