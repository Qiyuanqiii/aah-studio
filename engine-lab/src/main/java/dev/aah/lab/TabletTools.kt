package dev.aah.lab

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class TabletTools(
    private val activity: ComponentActivity,
    private val report: (String) -> Unit,
) : SampleTools {
    fun tools() = listOf(
        extensionTool("device_status", "Read basic Android device status, local time, and timezone.") { deviceStatus() },
        extensionTool("open_display_settings", "Hand off to Android display settings if the user wants to leave AAH and adjust them.") {
            openDisplaySettings()
        },
    )

    override fun deviceStatus(): String {
        val percent = activity.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
        val battery = percent?.let { "$it%" } ?: "不可用"
        val orientation = when (activity.resources.configuration.orientation) {
            Configuration.ORIENTATION_PORTRAIT -> "纵向"
            Configuration.ORIENTATION_LANDSCAPE -> "横向"
            else -> "未知"
        }
        val localTime = ZonedDateTime.now().format(DateTimeFormatter.ISO_ZONED_DATE_TIME)
        val status = "Android ${Build.VERSION.RELEASE}（SDK ${Build.VERSION.SDK_INT}）\n" +
            "制造商 ${Build.MANUFACTURER}\n型号 ${Build.MODEL}\n电量 $battery\n方向 $orientation\n设备时间 $localTime"
        report("device_status · $status")
        return status
    }

    override suspend fun openDisplaySettings(): String {
        val result = withContext(Dispatchers.Main.immediate) {
            openConfirmedSettings()
        }
        report("open_display_settings · $result")
        return result
    }

    private suspend fun openConfirmedSettings(): String {
        currentCoroutineContext().ensureActive()
        if (!isInForeground()) return "当前页面已离开前台，显示设置请求已结束。"
        return try {
            activity.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS))
            "已移交系统显示设置。"
        } catch (_: ActivityNotFoundException) {
            "系统没有可打开的显示设置页面。"
        } catch (_: SecurityException) {
            "系统拒绝打开显示设置。"
        }
    }

    private fun isInForeground(): Boolean = !activity.isFinishing && !activity.isDestroyed &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

}
