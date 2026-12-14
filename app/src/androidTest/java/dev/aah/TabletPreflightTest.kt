package dev.aah

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.aah.lab.ModelVault
import dev.aah.lab.ModelReasoningEffort
import dev.aah.lab.ProviderSettings
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Offline. Report only allowlisted, non-identifying settings. Never return a URI or a key. */
@RunWith(AndroidJUnit4::class)
class TabletPreflightTest {
    @Test fun configuration() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("aahPreflight") == "true")
        awaitTabletForeground()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val settings = ModelVault(app).load()
        val base = settings?.base?.toHttpUrl()
        val tree = app.getSharedPreferences("android-project", Context.MODE_PRIVATE)
            .getString("workspace_tree", null)?.let(Uri::parse)
        val writable = app.contentResolver.persistedUriPermissions.any {
            it.uri == tree && it.isReadPermission && it.isWritePermission
        }
        val state = JSONObject()
            .put("configured", settings != null)
            .put("officialDeepSeek", base?.host == "api.deepseek.com" && base.port == 443 && base.isHttps)
            .put("flash", settings?.model == ProviderSettings.DEFAULT_MODEL)
            .put("effort", settings?.reasoningEffort?.name ?: JSONObject.NULL)
            .put("maxOutputTokens", settings?.maxOutputTokens ?: JSONObject.NULL)
            .put("workspaceGranted", writable)
        instrumentation.sendStatus(2, Bundle().apply { putString("aahPreflight", state.toString()) })
    }
}

/** Optional guard for paired measurements. Do not rewrite the owner's saved model or limits. */
internal fun requireFlashSettings(settings: ProviderSettings) {
    val endpoint = settings.base.toHttpUrl()
    check(endpoint.host == "api.deepseek.com" && endpoint.port == 443 && endpoint.isHttps &&
        settings.model == ProviderSettings.DEFAULT_MODEL && settings.reasoningEffort == ModelReasoningEffort.HIGH &&
        settings.maxOutputTokens == 256_000) { "The saved model no longer matches the agreed Flash comparison" }
}

/** Host process only. Process group RSS is sampled separately on the device's elapsed-time clock. */
internal class TurnResources {
    private val pss = android.os.Debug.getPss()
    private val cpu = android.os.Process.getElapsedCpuTime()

    fun finish(startNanos: Long, durationNanos: Long): JSONObject {
        val used = android.os.Process.getElapsedCpuTime() - cpu
        return JSONObject().put("startElapsedMs", startNanos / 1_000_000)
            .put("endElapsedMs", (startNanos + durationNanos) / 1_000_000)
            .put("hostCpuMs", used).put("hostPssBeforeKiB", pss)
            .put("hostPssAfterKiB", android.os.Debug.getPss())
    }
}

/** Ask the test host to open AAH. A background instrumentation process may not start an activity. */
internal fun awaitTabletForeground() {
    if (InstrumentationRegistry.getArguments().getString("aahForeground") != "true") return
    val runner = InstrumentationRegistry.getInstrumentation()
    val monitor = ActivityLifecycleMonitorRegistry.getInstance()
    runner.sendStatus(2, Bundle().apply { putString("aahScreen", "opening") })
    val deadline = SystemClock.elapsedRealtime() + 30_000
    while (SystemClock.elapsedRealtime() < deadline) {
        var resumed = false
        runner.runOnMainSync {
            resumed = monitor.getActivitiesInStage(Stage.RESUMED).any {
                it.packageName == runner.targetContext.packageName && it.localClassName == "MainActivity"
            }
        }
        if (resumed) {
            runner.sendStatus(2, Bundle().apply { putString("aahScreen", "resumed") })
            return
        }
        SystemClock.sleep(100)
    }
    error("AAH did not reach the foreground before the benchmark")
}
