package dev.aah.lab

import android.annotation.SuppressLint
import android.content.Context
import androidx.javascriptengine.EvaluationResultSizeLimitExceededException
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptException
import androidx.javascriptengine.JavaScriptSandbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

@SuppressLint("RequiresFeature") // Heap and result limits are checked before opening an isolate.
internal suspend fun evaluateStudioWorkflowStep(context: Context, script: String, input: JsonObject): String =
    withTimeoutOrNull(STAGE_TIMEOUT_MS) {
        withContext(Dispatchers.IO) {
            check(JavaScriptSandbox.isSupported()) {
                "Project workflows require Android WebView with JavaScript sandbox support."
            }
            withProjectSandbox(context) { sandbox ->
                check(sandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE) &&
                    sandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT)) {
                    "The Android WebView must support JavaScript sandbox heap and result limits for project workflows."
                }
                val parameters = IsolateStartupParameters().apply {
                    setMaxHeapSizeBytes(32L * 1024 * 1024)
                    setMaxEvaluationReturnSizeBytes(STUDIO_WORKFLOW_STAGE_BYTES)
                }
                sandbox.createIsolate(parameters).use { isolate ->
                    val data = projectSandboxString(input.toString())
                    val code = "JSON.stringify((\n$script\n)(JSON.parse($data)))"
                    try {
                        isolate.evaluateJavaScriptAsync(code).awaitProjectSandboxFuture()
                    } catch (oversized: EvaluationResultSizeLimitExceededException) {
                        throw IllegalStateException(
                            "Workflow stage output exceeds $STUDIO_WORKFLOW_STAGE_BYTES UTF-8 bytes.", oversized,
                        )
                    } catch (error: JavaScriptException) {
                        throw IllegalStateException("JavaScript workflow: ${error.message ?: error.javaClass.simpleName}", error)
                    }
                }
            }
        }
    } ?: error("JavaScript workflow stage timed out after ${STAGE_TIMEOUT_MS / 1000} seconds.")

private const val STAGE_TIMEOUT_MS = 8_000L
