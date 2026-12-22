package dev.aah

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One-time merge gate. Run only on a fresh, disposable Android emulator. */
@RunWith(AndroidJUnit4::class)
class AahMergeGateDeviceTest : StudioUiFixture() {
    @Test fun launchStudio() = withRunningStudio { activity ->
        assertEquals("dev.aah", activity.packageName)
        assertEquals(MainActivity::class.java, activity.javaClass)
        assertFalse(activity.isFinishing)
        assertFalse(activity.isDestroyed)
        assertTrue("The actual Studio composer is not selected from the app process",
            find("任务指令").packageName.toString() == activity.packageName)
    }

    @Test fun buildsOfflineProjectWithLeadingBom() = withRunningStudio { activity ->
        val prefs = app.getSharedPreferences("android-project", Context.MODE_PRIVATE)
        check(!prefs.contains("workspace_tree")) { "The gate requires a fresh app install" }
        val tree = acquireFixtureWorkspace(activity)
        val modes = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            assertTrue(prefs.edit().putString("workspace_tree", tree.toString()).commit())
            runBlocking {
                val packageId = "dev.aah.mergegate.bom"
                ProjectRecoveryFixture.openTemplate(packageId, "Merge gate BOM").use { fixture ->
                    val settings = "settings.gradle.kts"
                    val appBuild = "app/build.gradle.kts"
                    val coreBuild = "core/build.gradle.kts"
                    val packagePath = packageId.replace('.', '/')
                    val appSource = "app/src/main/kotlin/$packagePath/MainActivity.kt"
                    val coreSourceDir = "core/src/main/java/$packagePath"
                    fixture.tools.replaceInFile(settings, "include(\":app\")", "include(\":app\", \":core\")")
                    // Only create the module root at the provider layer. File creation, snapshots,
                    // parser and compilation then travel through normal AndroidProjectTools.
                    checkNotNull(DocumentsContract.createDocument(app.contentResolver, fixture.uri,
                        DocumentsContract.Document.MIME_TYPE_DIR, "core"))
                    fixture.tools.writeFile(coreBuild, "plugins { id(\"java-library\") }\n")
                    fixture.tools.createDirectory(coreSourceDir)
                    fixture.tools.writeFile("$coreSourceDir/CoreCounter.java", """
                        package $packageId;
                        public final class CoreCounter {
                            private CoreCounter() {}
                            public static int bump(int value) { return value + 1; }
                        }
                    """.trimIndent())
                    fixture.tools.replaceInFile(appBuild, "dependencies {",
                        "dependencies {\n    implementation(project(\":core\"))")
                    fixture.tools.replaceInFile(appSource, "BasicText(stringResource(R.string.app_name))",
                        "BasicText(stringResource(R.string.app_name) + CoreCounter.bump(2))")
                    val scripts = listOf(settings, "build.gradle.kts", appBuild, coreBuild)
                    val expected = scripts.associateWith { path ->
                        val original = ProjectRecoveryTools.readSource(app, fixture.uri, path)
                        check(!original.startsWith('\uFEFF')) { "$path unexpectedly already had a BOM" }
                        "\uFEFF$original".also { fixture.tools.writeFile(path, it) }
                    }
                    for ((path, text) in expected) {
                        assertEquals("SAF did not persist a leading BOM for $path", text,
                            ProjectRecoveryTools.readSource(app, fixture.uri, path))
                    }

                    // The real built-in Android build: SAF snapshot -> parse -> AAPT2 -> Kotlin/DEX -> signed APK.
                    val receipt = fixture.tools.buildApk()
                    assertTrue(receipt, receipt.contains("已生成调试 APK"))
                    fixture.assertSignedApk(packageId, "MainActivity")
                    fixture.assertSignedApk(packageId, "CoreCounter")
                    assertEquals(1, fixture.buildCalls.get())
                    assertTrue(fixture.reports.joinToString("\n"),
                        fixture.reports.any { it.contains("准备离线 Compose SDK · $packageId") })
                    for ((path, text) in expected) {
                        assertEquals("The offline build changed $path", text,
                            ProjectRecoveryTools.readSource(app, fixture.uri, path))
                    }
                }
            }
        } finally {
            prefs.edit().remove("workspace_tree").commit()
            app.contentResolver.releasePersistableUriPermission(tree, modes)
        }
    }

    private fun withRunningStudio(block: (MainActivity) -> Unit) {
        check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Disposable Android emulator required" }
        instrumentation.setInTouchMode(true)
        val activity = instrumentation.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as MainActivity
        try {
            find("任务指令")
            block(activity)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun acquireFixtureWorkspace(activity: MainActivity): Uri {
        val authority = "com.android.externalstorage.documents"
        val documentId = "primary:Documents/AAHMergeGate"
        val initial = DocumentsContract.buildDocumentUri(authority, documentId)
        val selection = AtomicReference<Uri?>()
        val returned = CountDownLatch(1)
        lateinit var launcher: ActivityResultLauncher<Uri?>
        instrumentation.runOnMainSync {
            launcher = activity.activityResultRegistry.register("aah-merge-gate-workspace",
                ActivityResultContracts.OpenDocumentTree()) { picked ->
                selection.set(picked)
                returned.countDown()
            }
            launcher.launch(initial)
        }
        val oldInfo = ui.serviceInfo
        try {
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            clickPicker { node ->
                node.viewIdResourceName?.endsWith(":id/action_menu_select") == true ||
                    node.text?.toString()?.equals("Use this folder", ignoreCase = true) == true
            }
            clickPicker { node ->
                node.viewIdResourceName == "android:id/button1" ||
                    node.text?.toString()?.equals("Allow", ignoreCase = true) == true
            }
            check(returned.await(20, TimeUnit.SECONDS)) { "The system picker did not return a result" }
            val tree = checkNotNull(selection.get()) { "The system picker canceled the fixture workspace" }
            assertEquals(authority, tree.authority)
            assertEquals("Only the pre-created disposable subdirectory may be granted", documentId,
                DocumentsContract.getTreeDocumentId(tree))
            val modes = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            val resolver = app.contentResolver
            resolver.takePersistableUriPermission(tree, modes)
            check(resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission }) {
                "The provider did not grant persistent read/write access"
            }
            return tree
        } finally {
            ui.serviceInfo = oldInfo
            instrumentation.runOnMainSync { launcher.unregister() }
        }
    }

    private fun clickPicker(matches: (AccessibilityNodeInfo) -> Boolean) {
        fun nodes(root: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> = sequence {
            if (root == null) return@sequence
            yield(root)
            for (i in 0 until root.childCount) yieldAll(nodes(root.getChild(i)))
        }
        val deadline = SystemClock.uptimeMillis() + 25_000
        while (SystemClock.uptimeMillis() < deadline) {
            val button = nodes(ui.rootInActiveWindow)
                .filter { it.isVisibleToUser && it.packageName?.toString()?.endsWith(".documentsui") == true && matches(it) }
                .mapNotNull { node -> generateSequence(node) { it.parent }.firstOrNull { it.isClickable && it.isEnabled } }
                .firstOrNull()
            if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            SystemClock.sleep(100)
        }
        error("Required DocumentsUI button was not visible on the configured emulator")
    }
}
