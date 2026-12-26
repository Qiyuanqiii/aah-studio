package dev.aah

import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FixtureBoundaryDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun runUsesOnlyItsOwnImmediateDirectory() {
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "fixture-boundary")
        val run = "aah-qa-abcdefgh"
        val alias = root.resolve("aah-qa-abcdefgh9")
        try {
            val dir = ExternalDataFixtureActivity.runDirectory(root.toFile(), run, false)
            assertEquals(root.resolve(run).toFile().canonicalFile, dir)
            Files.createDirectory(dir.toPath())
            assertEquals(dir, ExternalDataFixtureActivity.runDirectory(root.toFile(), run, true))
            for (invalid in listOf("", "aah-qa-1234567", "$run/other", "$run%2Fother", "aah-qa-" + "a".repeat(41))) {
                assertThrows(IllegalArgumentException::class.java) {
                    ExternalDataFixtureActivity.runDirectory(root.toFile(), invalid, false)
                }
            }
            Files.createSymbolicLink(alias, dir.toPath())
            assertThrows(IOException::class.java) {
                ExternalDataFixtureActivity.runDirectory(root.toFile(), alias.fileName.toString(), true)
            }
        } finally {
            Files.deleteIfExists(alias)
            Files.deleteIfExists(root.resolve(run))
            Files.deleteIfExists(root)
        }
    }

    @Test fun exportRequiresAGrantedDocument() {
        val ungranted = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", "primary:Download/aah-no-grant.sqlite",
        )
        val tree = DocumentsContract.buildTreeDocumentUri(ungranted.authority!!, "primary:Download")
        for (uri in listOf(
            null, Uri.fromFile(app.cacheDir), Uri.parse("content://example.invalid/entry"), ungranted,
            ungranted.buildUpon().fragment("extra").build(),
            DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(ungranted)),
        )) {
            assertNull(SqliteFixtureActivity.exportDocument(app, uri))
        }
    }
}
