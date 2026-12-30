package dev.aah

import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.ProjectGitCredentials
import dev.aah.lab.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Local-only form test. Refuse to replace a pre-existing account, even on an opted-in device. */
@RunWith(AndroidJUnit4::class)
class StudioGitCredentialsDeviceTest : StudioUiFixture() {
    @Test fun saveReopenAndClearBoundAccount() {
        assumeTrue(args.getString("studioGitSettings") == "true" && args.getString("studioUi") == "true")
        val store = ProjectGitCredentials(app)
        val storage = app.getSharedPreferences("encrypted_git_credentials", Context.MODE_PRIVATE)
        val previous = store.load()
        previous?.token?.fill(Char(0))
        assumeTrue("Only run with an empty Git profile", previous == null)
        val address = "https://example.invalid/owner/mobile.git"
        val account = "example-user"
        val token = "test-only-studio-credential"
        val bound = "已绑定 · $address"
        try {
            withStudio(phone = true) {
                openForm()
                edit("HTTPS 仓库地址", address)
                edit("用户名", account)
                edit("访问令牌", token)
                assertTrue(current().any { it.isEditable && it.isPassword && it.text?.toString() != token })
                click("保存")
                find(bound)
                val saved = requireNotNull(store.load())
                try {
                    assertEquals(address, saved.repository)
                    assertEquals(account, saved.username)
                    assertTrue(token.toCharArray().contentEquals(saved.token))
                } finally {
                    saved.token.fill(Char(0))
                }
                assertTrue(storage.all.isNotEmpty())
                for (value in listOf(token, account, address)) assertFalse(value in storage.all.toString())
            }
            withStudio(phone = true) {
                openForm()
                find(bound)
                assertFalse(current().any { it.matches(account) || it.matches(token) })
                capture("git-bound")
                scrollTo("清除已保存的凭证")
                click("清除已保存的凭证")
                click("清除")
                find("保存")
                ui.waitForIdle(350, 5000)
                assertNull(store.load())
            }
        } finally {
            store.load()?.let {
                it.token.fill(Char(0))
                if (it.username == account && it.repository == address) store.clear()
            }
        }
    }

    private fun openForm() {
        click(app.getString(R.string.studio_settings_title))
        val page = app.getString(R.string.studio_settings_git)
        scrollTo(page)
        click(page)
        click(app.getString(R.string.studio_settings_git_open))
        find("HTTPS 仓库地址") { it.control()?.isEnabled == true }
    }

    private fun edit(label: String, value: String) {
        val row = find(label) { it.control()?.isEditable == true }.control()
        assertTrue(row?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }) == true)
    }
}
