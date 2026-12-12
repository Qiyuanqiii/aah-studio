package dev.aah.lab

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

internal data class UiStep(val tap: String, val expected: String)

internal val uiStepSchema = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(mapOf("tap_label" to extensionType("string"), "expected_text" to extensionType("string"))))
    put("required", JsonArray(listOf(JsonPrimitive("tap_label"), JsonPrimitive("expected_text"))))
    put("additionalProperties", false)
}

internal fun uiSteps(args: JsonObject): List<UiStep> {
    fun step(item: JsonObject): UiStep {
        fun field(key: String) = item.getValue(key).jsonPrimitive.content.also {
            require(it.isNotBlank() && it.length <= 160 && it.none(Char::isISOControl)) { "控件和预期文字每项最多 160 字" }
        }
        return UiStep(field("tap_label"), field("expected_text"))
    }
    val legacy = "tap_label" in args || "expected_text" in args
    require(!legacy || "steps" !in args) { "请选择单步或多步验收" }
    if (legacy) return listOf(step(args))
    return args["steps"]?.jsonArray.orEmpty().also { require(it.size <= 8) }.map { step(it.jsonObject) }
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
