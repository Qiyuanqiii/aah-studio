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
                    val code = "($workflowResultAdapter)(JSON.stringify((\n$script\n)(JSON.parse($data))))"
                    try {
                        isolate.evaluateJavaScriptAsync(code).awaitProjectSandboxFuture()
                    } catch (oversized: EvaluationResultSizeLimitExceededException) {
                        throw IllegalStateException(WORKFLOW_STAGE_TOO_LARGE, oversized)
                    } catch (error: JavaScriptException) {
                        throw IllegalStateException("JavaScript workflow: ${error.message ?: error.javaClass.simpleName}", error)
                    }
                }
            }
        }
    } ?: error("JavaScript workflow stage timed out after ${STAGE_TIMEOUT_MS / 1000} seconds.")

private const val STAGE_TIMEOUT_MS = 8_000L

// The isolate enforces its return limit before Kotlin can inspect a result. Only a completed
// workflow may return a preview. Never alter a call, its arguments or the state of a later stage.
private val workflowResultAdapter = """
    json => {
        const prefix = '{"done":';
        if (typeof json !== 'string' || json.length * 3 <= $STUDIO_WORKFLOW_STAGE_BYTES || !json.startsWith(prefix)) return json;
        let bytes = 0;
        for (const ch of json) {
            const cp = ch.codePointAt(0);
            bytes += cp < 128 ? 1 : cp < 2048 ? 2 : cp < 65536 ? 3 : 4;
            if (bytes > $STUDIO_WORKFLOW_STAGE_BYTES) break;
        }
        if (bytes <= $STUDIO_WORKFLOW_STAGE_BYTES) return json;
        const result = JSON.parse(json);
        const validDepth = (value, depth) => !value || typeof value !== 'object' ||
            (depth <= $MAX_WORKFLOW_JSON_DEPTH && Object.keys(value).every(key => validDepth(value[key], depth + 1)));
        if (Object.keys(result).length !== 1 || !validDepth(result, 1)) return json;
        const text = typeof result.done === 'string' ? result.done : json.slice(prefix.length, -1);
        const edge = i => {
            const c = text.charCodeAt(i);
            return c >= 0xdc00 && c <= 0xdfff ? i - 1 : i;
        };
        return JSON.stringify({done: {
            truncated: true,
            message: 'Partial result only. Return counts or selected matches instead. Do not repeat completed writes.',
            previewStart: text.slice(0, edge(512)),
            previewEnd: text.slice(edge(text.length - 512))
        }});
    }
""".trimIndent()
