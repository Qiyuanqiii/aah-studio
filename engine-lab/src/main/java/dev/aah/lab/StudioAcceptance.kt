package dev.aah.lab

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

// 每步含一次观察、一次动作和一次等待，而一次验收会话只有 120 秒。
internal const val uiStepLimit = 16

internal enum class UiAction(val wire: String) {
    TAP("tap"), LONG_PRESS("long_press"), SCROLL("scroll"), INPUT("input");

    companion object {
        fun of(value: String): UiAction? = entries.firstOrNull { it.wire == value }
    }
}

internal enum class UiScroll(val wire: String) { FORWARD("forward"), BACKWARD("backward") }

internal data class UiStep(
    val action: UiAction = UiAction.TAP,
    val tap: String = "",
    val expected: String,
    val input: String = "",
    val scroll: UiScroll = UiScroll.FORWARD,
) {
    // 输入文字会留在被测应用里，不进阶段描述、回执与证据。
    fun describe(): String = when (action) {
        UiAction.TAP -> tap
        UiAction.LONG_PRESS -> "长按 $tap"
        UiAction.INPUT -> "输入 $tap"
        UiAction.SCROLL -> if (tap.isEmpty()) "滚动 ${scroll.wire}" else "滚动 $tap ${scroll.wire}"
    }
}

/** Serialize the public step result after the GUI verifier has observed its exact text. */
internal fun UiStep.verifiedReceipt(observed: String): JsonObject = buildJsonObject {
    put("status", "VERIFIED")
    put("action", action.wire)
    if (tap.isNotEmpty()) put("clicked", tap)
    put("observed", observed)
}

private val uiStepFields = setOf("action", "tap_label", "expected_text", "input_text", "scroll_direction")

private fun enumSchema(values: List<String>) = buildJsonObject {
    put("type", "string")
    put("enum", JsonArray(values.map { JsonPrimitive(it) }))
}

internal val uiStepSchema = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(mapOf(
        "action" to enumSchema(UiAction.entries.map { it.wire }),
        "tap_label" to extensionType("string"),
        "expected_text" to extensionType("string"),
        "input_text" to extensionType("string"),
        "scroll_direction" to enumSchema(UiScroll.entries.map { it.wire }),
    )))
    // tap_label 的必填性随 action 变化，由 uiSteps 按步骤类型核对。
    put("required", JsonArray(listOf(JsonPrimitive("expected_text"))))
    put("additionalProperties", false)
}

internal fun uiSteps(args: JsonObject): List<UiStep> {
    fun field(item: JsonObject, key: String): String {
        val value = (item[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        require(value != null) { "步骤缺少 $key" }
        require(value.isNotBlank() && value.length <= 160 && value.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) { "$key 每项最多 160 字" }
        return value
    }
    fun step(item: JsonObject, strict: Boolean): UiStep {
        if (strict) require(item.keys.all(uiStepFields::contains)) { "步骤含未知字段" }
        val action = (item["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(UiAction::of)
        require(action != null || "action" !in item) { "未知的步骤类型" }
        val scroll = (item["scroll_direction"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.let { wire -> UiScroll.entries.firstOrNull { it.wire == wire } }
        require(scroll != null || "scroll_direction" !in item) { "未知的滚动方向" }
        require("input_text" !in item || action == UiAction.INPUT) { "input_text 只用于 input 步骤" }
        require("scroll_direction" !in item || action == UiAction.SCROLL) { "scroll_direction 只用于 scroll 步骤" }
        val expected = field(item, "expected_text")
        return when (action) {
            null, UiAction.TAP -> UiStep(tap = field(item, "tap_label"), expected = expected)
            UiAction.LONG_PRESS -> UiStep(UiAction.LONG_PRESS, field(item, "tap_label"), expected)
            UiAction.INPUT -> UiStep(UiAction.INPUT, field(item, "tap_label"), expected, field(item, "input_text"))
            UiAction.SCROLL -> {
                require(scroll != null) { "scroll 步骤缺少 scroll_direction" }
                UiStep(UiAction.SCROLL, item["tap_label"]?.let { field(item, "tap_label") }.orEmpty(), expected, scroll = scroll)
            }
        }
    }
    val legacy = "tap_label" in args || "expected_text" in args
    require(!legacy || "steps" !in args) { "请选择单步或多步验收" }
    if (legacy) return listOf(step(args, strict = false))
    return args["steps"]?.jsonArray.orEmpty()
        .also { require(it.size <= uiStepLimit) { "验收步骤最多 $uiStepLimit 步" } }
        .map { step(it.jsonObject, strict = true) }
}

internal fun requireSafeUiSteps(steps: List<UiStep>) {
    if (steps.any { ToolApprovalPolicy.isDangerousUiLabel(it.tap) }) throw ToolApprovalDenied("审批已拦截危险界面操作")
}

internal fun ProviderSettings.acceptsWindowImage(): Boolean = responsesUrl.host == "api.openai.com" &&
    responsesUrl.port == 443 && Regex("""gpt-(?:4o|4\.1|5(?:\.\d+)?)(?:-mini|-nano)?""").matches(model)

@RequiresApi(34)
internal suspend fun GuiVerificationService.captureStudioWindow(id: Int): ByteArray {
    val reply = CompletableDeferred<ByteArray>()
    val executor = Executors.newSingleThreadExecutor()
    try {
        takeScreenshotOfWindow(id, executor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onFailure(errorCode: Int) { reply.completeExceptionally(IllegalStateException("系统拒绝窗口截图 · $errorCode")) }
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                try {
                    screenshot.hardwareBuffer.use { hardware ->
                        val bitmap = checkNotNull(Bitmap.wrapHardwareBuffer(hardware, screenshot.colorSpace))
                        val ratio = minOf(1f, 1280f / maxOf(bitmap.width, bitmap.height))
                        val scaled = Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).toInt().coerceAtLeast(1),
                            (bitmap.height * ratio).toInt().coerceAtLeast(1), true)
                        try {
                            val stream = ByteArrayOutputStream()
                            check(scaled.compress(Bitmap.CompressFormat.JPEG, 85, stream))
                            reply.complete(stream.toByteArray())
                        } finally {
                            if (scaled !== bitmap) scaled.recycle()
                            bitmap.recycle()
                        }
                    }
                } catch (e: Exception) { reply.completeExceptionally(e) }
            }
        })
        return withTimeoutOrNull(5000) { reply.await() } ?: error("等待目标窗口截图超时")
    } finally { executor.shutdown() }
}
