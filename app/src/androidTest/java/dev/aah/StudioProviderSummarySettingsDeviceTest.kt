package dev.aah

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.ModelVault
import dev.aah.lab.R
import java.security.KeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Requires a fresh, network-disabled emulator profile. The fixture never sends a task. */
@RunWith(AndroidJUnit4::class)
class StudioProviderSummarySettingsDeviceTest : StudioUiFixture() {
    @Test fun supportedConnectionRequiresExplicitOptInAndCanDisableAgain() = isolatedProfile {
        withStudio(phone = true) { verifySettings() }
    }

    private fun verifySettings() {
        val vault = ModelVault(app)
        chooseEngine("AAH")
        val label = app.getString(R.string.studio_provider_summary_enable)
        openModel()
        edit("Base URL", "https://api.openai.com/v1")
        edit(app.getString(R.string.studio_settings_model_name), "gpt-6.3-astra")
        edit("API Key", StudioProviderSummaryVisualFixture.FAKE_KEY)
        fun selected() = find(label) { it.control()?.isCheckable == true }.control()?.chosen() == true
        scrollTo(label)
        assertFalse(selected())
        click(label)
        find(label) { it.control()?.chosen() == true }
        save()

        assertEquals("gpt-6.3-astra", vault.load()?.model)
        // Saving unrelated connection changes while Codex is selected cannot forget the AAH choice.
        chooseEngine("Codex")
        openModel()
        scrollTo(label)
        assertTrue(selected())
        assertFalse(find(label).radioControl()?.isEnabled == true)
        save()
        chooseEngine("AAH")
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
        find(app.getString(R.string.studio_home_task_input))
    }

    @Test fun syntheticSummaryUsesProductionConversationCard() {
        assumeTrue(args.getString("studioSummaryVisual") == "true")
        isolatedProfile {
            StudioProviderSummaryVisualFixture.show(app).use {
                withStudio(phone = true) {
                    scrollTo(app.getString(R.string.studio_provider_summary_heading))
                    find(StudioProviderSummaryVisualFixture.SUMMARY)
                    // The device is a confirmed offline, empty test profile with only synthetic content.
                    val name = "aah-summary-visual.png"
                    val file = requireNotNull(app.getExternalFilesDir(null)).resolve(name)
                    check(!file.exists()) { "Move the previous synthetic screenshot out of the test profile first" }
                    val screenshot = requireNotNull(ui.takeScreenshot())
                    try {
                        file.outputStream().use { check(screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                    } finally { screenshot.recycle() }
                    instrumentation.sendStatus(0, Bundle().apply { putString("studioSummaryCapture", file.absolutePath) })
                }
            }
        }
    }

    private fun isolatedProfile(block: () -> Unit) {
        assumeTrue(args.getString("studioSummary") == "true" && args.getString("studioUi") == "true")
        ui.adoptShellPermissionIdentity(Manifest.permission.ACCESS_NETWORK_STATE)
        try {
            val connectivity = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
            check(connectivity.activeNetwork == null) { "Use a dedicated emulator with networking disabled" }
        } finally { ui.dropShellPermissionIdentity() }

        val model = app.getSharedPreferences("encrypted_model_settings", Context.MODE_PRIVATE)
        val plans = app.getSharedPreferences("encrypted_chatgpt_accounts", Context.MODE_PRIVATE)
        val engine = app.getSharedPreferences("studio-engine", Context.MODE_PRIVATE)
        assertTrue("Use an empty QA profile without credentials or accounts", model.all.isEmpty() && plans.all.isEmpty())
        val previousEngine = engine.getString("kind", null)
        val vault = ModelVault(app)
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val modelKeyAlias = "dev.aah.model_settings.v1"
        val hadKey = store.containsAlias(modelKeyAlias)
        assertNull(vault.load())
        try { block() } finally {
            val key = vault.load()?.key
            check(key == null || key == StudioProviderSummaryVisualFixture.FAKE_KEY) { "Profile changed outside this fixture" }
            assertTrue(model.edit().remove("settings_v1").commit())
            if (!hadKey && store.containsAlias(modelKeyAlias)) store.deleteEntry(modelKeyAlias)
            assertTrue(engine.edit().putString("kind", previousEngine).commit())
            assertTrue(model.all.isEmpty() && plans.all.isEmpty())
            assertNull(vault.load())
            assertEquals(hadKey, store.containsAlias(modelKeyAlias))
            assertEquals(previousEngine, engine.getString("kind", null))
        }
    }

    private fun chooseEngine(name: String) {
        click(app.getString(R.string.studio_settings_title))
        val enginePage = app.getString(R.string.studio_settings_engine)
        scrollTo(enginePage)
        click(enginePage)
        if (!radio(name).chosen()) selectRadio(name)
        click(app.getString(R.string.studio_settings_close))
        find(app.getString(R.string.studio_home_task_input))
    }

    private fun openModel() {
        if (current().any { it.matches(app.getString(R.string.studio_open_navigation)) }) click(app.getString(R.string.studio_open_navigation))
        click(app.getString(R.string.studio_settings_title))
        val modelPage = app.getString(R.string.studio_settings_model)
        scrollTo(modelPage)
        click(modelPage)
        find("Base URL")
    }

    private fun save() {
        val saveModel = app.getString(R.string.studio_settings_save_model)
        scrollTo(saveModel)
        click(saveModel)
        find(app.getString(R.string.studio_home_task_input))
    }

    private fun edit(label: String, value: String) {
        val row = find(label) { it.control()?.isEditable == true }.control()
        assertTrue(row?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }) == true)
    }
}
