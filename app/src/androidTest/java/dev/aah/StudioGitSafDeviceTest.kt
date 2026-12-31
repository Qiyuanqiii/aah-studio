package dev.aah

import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aah.lab.R
import dev.aah.lab.ToolApprovalDenied
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Requires a disposable workspace granted with the system folder picker. No network or provider keys. */
@RunWith(AndroidJUnit4::class)
class StudioGitSafDeviceTest : StudioUiFixture() {
    @Test fun commitsTwiceThroughTheGrantedTreeAndRefusesAnUnapprovedPush() {
        assumeTrue(args.getString("studioGitSaf") == "true")
        ProjectRecoveryFixture.open().use { fixture ->
            val resolver = fixture.app.contentResolver
            fun folder(parent: Uri, name: String) = requireNotNull(DocumentsContract.createDocument(
                resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name))
            fun file(parent: Uri, name: String, body: String) {
                val uri = requireNotNull(DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name))
                requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(body.toByteArray()) }
            }
            val git = folder(fixture.uri, ".git")
            folder(git, "objects")
            folder(folder(git, "refs"), "heads")
            file(git, "HEAD", "ref: refs/heads/main\n")
            file(git, "config", "[core]\n\trepositoryformatversion = 0\n\tbare = false\n")
            file(fixture.uri, "local.properties", "fixture.value=private\n")

            val tools = ProjectRecoveryTools.open(fixture.app, fixture.uri, {}, {})
            fun commit(message: String) = JSONObject(tools.gitCommit(message, "Fixture", "test@example.invalid"))
            fun review(message: String) = StudioGitApprovalTools(tools, buildJsonObject {
                put("message", message)
                put("author_name", "Fixture")
                put("author_email", "test@example.invalid")
            })
            assertThrows(ToolApprovalDenied::class.java) { commit("Seed") }
            review("Seed").selectPaths(setOf(RECOVERY_COUNTER_PATH))
            val first = commit("Seed")
            fun paths(key: String) = first.getJSONArray(key).let { items -> List(items.length(), items::getString) }
            val committed = paths("committed")
            assertEquals(listOf(RECOVERY_COUNTER_PATH), committed)
            assertTrue(RECOVERY_TEST_PATH in paths("unselected"))
            assertFalse("local.properties" in committed)
            assertTrue("local.properties" in paths("excluded"))
            assertThrows(ToolApprovalDenied::class.java) { commit("Seed") }
            review("Stale").selectPaths(setOf(RECOVERY_TEST_PATH))
            tools.replaceInFile(RECOVERY_COUNTER_PATH, RECOVERY_BEFORE, RECOVERY_AFTER)
            val stale = assertThrows(IOException::class.java) { commit("Stale") }
            assertTrue(stale.message.orEmpty().contains("重新确认"))
            assertThrows(ToolApprovalDenied::class.java) { commit("Stale") }
            if (args.getString("studioUi") == "true") withStudio {
                runBlocking {
                    fun ask() = review("Increment").let { dialog ->
                        async(Dispatchers.Main) {
                            runCatching {
                                dialog.confirm(dialog.request(app))
                            }
                        }
                    }
                    val refused = ask()
                    find("选择 Git 提交内容")
                    click(app.getString(R.string.studio_approval_deny))
                    assertTrue(refused.await().exceptionOrNull() is ToolApprovalDenied)
                    assertThrows(ToolApprovalDenied::class.java) { commit("Increment") }
                    val accepted = ask()
                    find("选择 Git 提交内容")
                    scrollTo(RECOVERY_COUNTER_PATH)
                    click(RECOVERY_COUNTER_PATH)
                    val commitOne = app.resources.getQuantityString(R.plurals.studio_approval_commit_files, 1, 1)
                    scrollTo(commitOne)
                    capture("git-commit-selection")
                    click(commitOne)
                    accepted.await().getOrThrow()
                }
            } else review("Increment").selectPaths(setOf(RECOVERY_COUNTER_PATH))
            val second = commit("Increment")
            assertEquals(1, second.getInt("committed_count"))
            assertEquals(RECOVERY_COUNTER_PATH, second.getJSONArray("committed").getString(0))
            val log = JSONObject(tools.gitLog(2, 0)).getJSONArray("commits")
            assertEquals(second.getString("commit"), log.getJSONObject(0).getString("id"))
            assertEquals(first.getString("commit"), log.getJSONObject(1).getString("id"))
            assertFalse(tools.gitStatus().contains(RECOVERY_COUNTER_PATH))
            assertTrue(tools.gitStatus().contains("?? $RECOVERY_TEST_PATH"))
            assertThrows(ToolApprovalDenied::class.java) { tools.gitPush() }
        }
    }
}
