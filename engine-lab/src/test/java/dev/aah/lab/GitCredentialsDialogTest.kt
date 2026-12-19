package dev.aah.lab

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitCredentialsDialogTest {
    @Test
    fun savingStoresTheCredentialAndTheFormOnlyReportsConfigured() {
        val vault = MemoryVault()
        val session = session(vault)
        val token = "example-token-value".toCharArray()

        session.save("https://example.com/owner/repo.git", "octocat", token)

        assertTrue(session.state.configured)
        assertNull(session.state.failure)
        // 令牌用完即清零，界面仅显示绑定的仓库。
        assertTrue(token.all { it == Char(0) })
        assertFalse(session.state.toString().contains("example-token-value"))
        // 落盘的是可读回的凭证，刷新时仅展示仓库信息。
        assertEquals("octocat", ProjectGitCredentials(vault).load()!!.username)
        session.refresh()
        assertEquals("https://example.com/owner/repo.git", session.state.repository)
        assertTrue(session.state.configured)
        assertNull(session.state.failure)
        assertFalse(session.state.toString().contains("example-token-value"))
    }

    @Test
    fun rejectedInputKeepsTheSavedCredentialAndNeverEchoesTheToken() {
        val vault = MemoryVault()
        val session = session(vault)
        session.save("https://example.com/owner/repo.git", "octocat", "example-token-value".toCharArray())

        val rejected = "example-token-value-2".toCharArray()
        session.save("https://example.com/owner/repo.git", "", rejected)

        assertNotNull(session.state.failure)
        assertFalse(session.state.failure!!.contains("example-token-value"))
        // 失败不留半份配置，也不会把表单说成未配置。
        assertTrue(session.state.configured)
        assertTrue(rejected.all { it == Char(0) })
        assertEquals("octocat", ProjectGitCredentials(vault).load()!!.username)
        assertFalse(session.state.toString().contains("example-token-value"))
    }

    @Test
    fun clearingRemovesTheSavedCredential() {
        val vault = MemoryVault()
        val session = session(vault)
        session.save("https://example.com/owner/repo.git", "octocat", "example-token-value".toCharArray())
        assertTrue(session.state.configured)

        session.clear()

        assertFalse(session.state.configured)
        assertNull(session.state.failure)
        // 清除是把配置覆盖成空状态而不是删条目：读回等同未配置。
        assertTrue(vault.state!!.isEmpty())
        assertNull(ProjectGitCredentials(vault).load())
        session.refresh()
        assertFalse(session.state.configured)
        assertNull(session.state.failure)
    }

    @Test
    fun anUnreadableSavedCredentialOffersClearInsteadOfDegrading() {
        val vault = MemoryVault(failure = IllegalStateException("keystore locked"))
        val session = session(vault)

        session.refresh()

        assertFalse(session.state.configured)
        assertTrue(session.state.unreadableSaved)
        assertEquals(gitCredentialsUnreadableMessage, session.state.failure)

        session.clear()

        assertFalse(session.state.unreadableSaved)
        assertNull(session.state.failure)
        assertTrue(vault.state!!.isEmpty())
    }

    @Test
    fun withoutASavedCredentialTheFormReportsNothingConfigured() {
        val session = session(MemoryVault())

        session.refresh()

        assertFalse(session.state.configured)
        assertFalse(session.state.unreadableSaved)
        assertNull(session.state.failure)
    }

    @Test
    fun commitApprovalShowsTheAuthorAndTheMessage() {
        val message = "Fix the crash when the picker is empty"
        val details = gitCommitApprovalDetails(commitArgs(message = message, name = "Octo Cat", email = "octocat@example.com")) { it }

        assertEquals(
            listOf(
                "作者  Octo Cat",
                "邮箱  octocat@example.com",
                "提交信息（${message.length} 字符）  $message",
            ),
            details,
        )
    }

    @Test
    fun commitApprovalBoundsTheMessageAndGoesThroughTheSharedRedaction() {
        val long = "x".repeat(600)
        val details = gitCommitApprovalDetails(commitArgs(message = long, name = "Octo Cat", email = "octocat@example.com")) { it }

        assertEquals(3, details.size)
        assertEquals("提交信息（600 字符）  ${"x".repeat(500)}…", details.last())

        // 提交信息与其它审批条目走同一个格式化函数：换行被折叠，身份与信息都不会原样绕过它。
        val folded = gitCommitApprovalDetails(commitArgs(message = "subject\n\nbody", name = "Octo Cat", email = "octocat@example.com")) {
            it.filterNot(Char::isISOControl)
        }
        assertEquals("提交信息（13 字符）  subjectbody", folded.last())
    }

    @Test
    fun commitApprovalOmitsFieldsTheModelDidNotProvide() {
        val details = gitCommitApprovalDetails(buildJsonObject { put("message", "Only a message") }) { it }

        assertEquals(listOf("提交信息（14 字符）  Only a message"), details)
    }

    private fun session(vault: MemoryVault) = GitCredentialsSession(StoreGitCredentials(ProjectGitCredentials(vault)))

    private fun commitArgs(message: String, name: String, email: String) = buildJsonObject {
        put("message", message)
        put("author_name", name)
        put("author_email", email)
    }

    private class MemoryVault(private val failure: Exception? = null) : GitCredentialsVault {
        var state: JsonObject? = null
            private set

        override fun read(): JsonObject? {
            failure?.let { throw it }
            return state
        }

        override fun write(state: JsonObject) {
            this.state = state
        }

        // 与 EncryptedGitCredentialsVault 一致：清除不留原配置内容，只覆盖成空状态。
        override fun clear() {
            state = JsonObject(emptyMap())
        }
    }
}
