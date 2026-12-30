package dev.aah.lab

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Main turn outcome aggregation: a rejected proposal is not an uncertain physical action. */
internal class StudioMainToolResults(
    private val line: (String) -> Unit,
    private val recordResult: (String, JsonObject, JsonObject) -> Unit,
) {
    private val toolOutcomes = ConcurrentHashMap<String, Boolean>()
    private val calendarRejected = AtomicBoolean(false)
    private val verifiedDeviceOutcomes = mapOf(
        "set_alarm" to setOf("scheduled"),
        "cancel_alarm" to setOf("cancelled", "already_inactive"),
        "create_calendar_event" to setOf("created", "already_exists"),
        "cancel_calendar_event" to setOf("cancelled", "already_absent"),
        "search_browser" to setOf("results_observed"),
        "launch_app" to setOf("OPENED"),
        "click_screen" to setOf("VERIFIED"),
    )

    fun calendarRejectedBeforeDispatch() {
        calendarRejected.set(true)
        line(CALENDAR_SENSITIVE_LOG)
        // No ledger settlement or replacement of any earlier verified/uncertain result.
    }

    fun report(name: String, args: JsonObject, result: JsonObject) {
        if (result["scopeChanged"] != JsonPrimitive(true) &&
            name in setOf("apply_project_patch", "install_project_apk", "verify_project_ui")) {
            toolOutcomes[name] = result["success"] == JsonPrimitive(true)
        }
        verifiedDeviceOutcomes[name]?.let { expected ->
            val content = (result["contentItems"] as? JsonArray)?.singleOrNull() as? JsonObject
            val text = content?.outcomeString("text").orEmpty()
            val status = runCatching { (Json.parseToJsonElement(text) as? JsonObject)?.outcomeString("status") }.getOrNull()
            toolOutcomes[name] = result["success"] == JsonPrimitive(true) && status in expected
            line("$name · ${status ?: "未核验"}")
        }
        recordResult(name, args, result)
    }

    suspend fun completion(installOutcome: String?, gradleOutcome: suspend () -> String?): String = when {
        verifiedDeviceOutcomes.keys.any { toolOutcomes[it] == false } -> "部分设备操作待核验"
        toolOutcomes["install_project_apk"] == false || toolOutcomes["verify_project_ui"] == false ||
            installOutcome in setOf("unknown", "unverified") -> "安装或界面验收未核验"
        toolOutcomes["apply_project_patch"] == false -> "补丁未完整应用"
        else -> gradleOutcome() ?: if (calendarRejected.get()) CALENDAR_BLOCKED_COMPLETION else "任务完成"
    }
}
private fun JsonObject.outcomeString(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
