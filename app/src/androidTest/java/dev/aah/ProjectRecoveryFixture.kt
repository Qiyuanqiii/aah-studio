package dev.aah

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.SampleTools
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal const val RECOVERY_APP_ID = "dev.aah.recovery.fixture"
internal const val RECOVERY_COUNTER_PATH = "app/src/main/kotlin/dev/aah/recovery/fixture/Counter.kt"
internal const val RECOVERY_TEST_PATH = "app/src/test/kotlin/dev/aah/recovery/fixture/CounterTest.kt"
internal const val RECOVERY_BEFORE = "fun increment(value: Int): Int = value"
internal const val RECOVERY_AFTER = "fun increment(value: Int): Int = value + 1"

internal class ProjectRecoveryFixture private constructor(
    val app: Context,
    val workspace: File,
    private val uri: Uri,
) : AutoCloseable {
    val reports = CopyOnWriteArrayList<String>()
    val editCalls = AtomicInteger()
    val buildCalls = AtomicInteger()
    val testCalls = AtomicInteger()
    val artifact = AtomicReference<File?>()
    private val artifacts = CopyOnWriteArrayList<File>()
    private val project = ProjectRecoveryTools.open(app, uri, { reports.add(it) }, { output ->
        if (output != null) artifacts.add(output)
        artifact.set(output)
    })
    val tools = object : SampleTools by project {
        override fun replaceInFile(path: String, old: String, new: String): String {
            editCalls.incrementAndGet()
            return project.replaceInFile(path, old, new)
        }

        override suspend fun buildApk(): String {
            buildCalls.incrementAndGet()
            return project.buildApk()
        }

        override suspend fun testProject(): String {
            testCalls.incrementAndGet()
            return project.testProject()
        }
    }

    private fun seed() {
        project.writeFile(RECOVERY_COUNTER_PATH, "package $RECOVERY_APP_ID\n\n$RECOVERY_BEFORE\n")
        project.writeFile(RECOVERY_TEST_PATH, """
            package $RECOVERY_APP_ID

            import org.junit.Assert.assertEquals
            import org.junit.Test

            class CounterTest {
                @Test fun advancesCounter() = assertEquals(3, increment(2))
            }
        """.trimIndent() + "\n")
    }

    fun sources(): Map<String, String> = tools.listFiles().lineSequence().filter(String::isNotBlank).associateWith {
        ProjectRecoveryTools.readSource(app, uri, it)
    }

    fun verifyLegacyArchive() = ProjectRecoveryTools.verifyLegacyArchive(app, uri, assertSignedApk(), RECOVERY_APP_ID, workspace)

    fun assertSignedApk(applicationId: String = RECOVERY_APP_ID, className: String = "CounterKt"): File {
        val apk = requireNotNull(artifact.get()) { "No APK was published by build_apk" }
        assertTrue(apk.isFile && apk.length() > 0)
        @Suppress("DEPRECATION")
        val metadata = requireNotNull(app.packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES))
        assertEquals(applicationId, metadata.packageName)
        assertTrue("APK must expose its signing certificate", metadata.signingInfo?.apkContentsSigners?.isNotEmpty() == true)
        ZipFile(apk).use { archive ->
            val dex = requireNotNull(archive.getEntry("classes.dex"))
            val bytes = archive.getInputStream(dex).use { it.readBytes() }.toString(Charsets.ISO_8859_1)
            assertTrue(bytes.startsWith("dex\n"))
            assertTrue("Project Kotlin class must be present in the APK", "L${applicationId.replace('.', '/')}/$className;" in bytes)
        }
        return apk
    }

    override fun close() {
        try {
            releaseProject(app, uri)
        } finally {
            artifacts.forEach { it.delete() }
            workspace.deleteRecursively()
        }
    }

    companion object {
        fun open(): ProjectRecoveryFixture = create(RECOVERY_APP_ID, "Recovery fixture", true)

        fun openTemplate(applicationId: String, name: String) = create(applicationId, name, false)

        private fun create(applicationId: String, name: String, counter: Boolean): ProjectRecoveryFixture {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val tree = requireNotNull(app.getSharedPreferences("android-project", Context.MODE_PRIVATE)
                .getString("workspace_tree", null)?.let(Uri::parse)) {
                "Select a writable Android project workspace in AAH before running the recovery tests"
            }
            check(app.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission }) {
                "The saved workspace must grant both read and write access"
            }
            val workspace = Files.createTempDirectory(app.cacheDir.toPath(), "project-recovery-").toFile()
            var uri: Uri? = null
            try {
                val directory = ProjectRecoveryTools.createFixture(app, tree, "aah-recovery-${UUID.randomUUID()}", applicationId, name)
                uri = directory
                return ProjectRecoveryFixture(app, workspace, directory).apply { if (counter) seed() }
            } catch (error: Exception) {
                try {
                    uri?.let { releaseProject(app, it) }
                } catch (cleanupError: Exception) {
                    error.addSuppressed(cleanupError)
                } finally {
                    workspace.deleteRecursively()
                }
                throw error
            }
        }

        private fun releaseProject(app: Context, uri: Uri) {
            val documentId = DocumentsContract.getDocumentId(uri)
            check(documentId != DocumentsContract.getTreeDocumentId(uri)) { "Refusing to delete the workspace tree" }
            check(DocumentsContract.deleteDocument(app.contentResolver, uri)) { "Could not remove recovery fixture $documentId" }
        }
    }
}
