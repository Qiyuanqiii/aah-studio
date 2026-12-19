package dev.aah

import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.ToolApprovalDenied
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
class StudioGitSafDeviceTest {
    @Test fun commitsTwiceThroughTheGrantedTreeAndRefusesAnUnapprovedPush() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("studioGitSaf") == "true")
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

            val tools = fixture.tools
            val first = JSONObject(tools.gitCommit("Seed", "Fixture", "test@example.invalid"))
            fun paths(key: String) = first.getJSONArray(key).let { items -> List(items.length(), items::getString) }
            val committed = paths("committed")
            assertTrue("Actual committed paths: $committed", RECOVERY_COUNTER_PATH in committed)
            assertFalse("local.properties" in committed)
            assertTrue("local.properties" in paths("excluded"))
            tools.replaceInFile(RECOVERY_COUNTER_PATH, RECOVERY_BEFORE, RECOVERY_AFTER)
            val second = JSONObject(tools.gitCommit("Increment", "Fixture", "test@example.invalid"))
            assertEquals(1, second.getInt("committed_count"))
            assertEquals(RECOVERY_COUNTER_PATH, second.getJSONArray("committed").getString(0))
            val log = JSONObject(tools.gitLog(2, 0)).getJSONArray("commits")
            assertEquals(second.getString("commit"), log.getJSONObject(0).getString("id"))
            assertEquals(first.getString("commit"), log.getJSONObject(1).getString("id"))
            assertFalse(tools.gitStatus().contains(RECOVERY_COUNTER_PATH))
            assertThrows(ToolApprovalDenied::class.java) { tools.gitPush() }
        }
    }
}
