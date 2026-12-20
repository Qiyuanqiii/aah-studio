package dev.aah.lab

import android.annotation.SuppressLint
import android.content.Context
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptSandbox
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

private const val MAX_SCRIPT_BYTES = 8 * 1024
internal const val PROJECT_SCRIPT_INPUT_BYTES = 48 * 1024
internal const val PROJECT_SCRIPT_INPUT_TOO_LARGE =
    "脚本输入文件超过 48 KiB，未运行脚本。缩短命令无效。请改用 search_project 定位标记、" +
        "read_project_lines 按 first_line 和 first_column 读取所需片段，不必通读或重写。"
internal const val MAX_SHELL_OUTPUT_CHARS = 4096
private const val TIMEOUT_MS = 8_000L
private val projectSandboxLock = Mutex()
private var abandonedConnection: CompletableDeferred<Unit>? = null

/** Only a host executor can associate the command's exit status with its formatted output. */
data class ProjectScriptResult(val text: String, val exitCode: Int? = null)

/** Runs Bash in a fresh sandbox. [input] is available on stdin and at /workspace/input in memory. */
suspend fun runProjectScript(context: Context, script: String, input: String): String =
    runProjectScriptWithReceipt(context, script, input).text

internal suspend fun runProjectScriptWithReceipt(context: Context, script: String, input: String): ProjectScriptResult {
    require(script.isNotBlank() && script.length <= MAX_SCRIPT_BYTES &&
        script.toByteArray(Charsets.UTF_8).size <= MAX_SCRIPT_BYTES) { "脚本须为 1 至 8192 字节的 UTF-8 文本" }
    requireProjectScriptInput(input)
    return withTimeoutOrNull(TIMEOUT_MS) {
        withContext(Dispatchers.IO) { evaluateProjectScript(context.applicationContext, script, input) }
    } ?: shellResult(124, error = "脚本执行超时。")
}

// Never evaluate a script on a prefix: even a successful check could miss the end of the file.
internal fun requireProjectScriptInput(input: String) {
    require(input.length <= PROJECT_SCRIPT_INPUT_BYTES && input.toByteArray(Charsets.UTF_8).size <= PROJECT_SCRIPT_INPUT_BYTES) {
        PROJECT_SCRIPT_INPUT_TOO_LARGE
    }
}

@SuppressLint("RequiresFeature") // Check process, promises, heap, and streaming IPC before using them.
private suspend fun evaluateProjectScript(context: Context, script: String, input: String): ProjectScriptResult {
    if (!JavaScriptSandbox.isSupported()) return shellResult(125, error = "此设备的 Android WebView 不支持脚本沙箱。")
    return try {
        withProjectSandbox(context) { sandbox ->
            val required = listOf(
                JavaScriptSandbox.JS_FEATURE_PROMISE_RETURN,
                JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE,
                JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT,
            )
            if (!required.all(sandbox::isFeatureSupported)) {
                return@withProjectSandbox shellResult(125, error = "此设备的 Android WebView 缺少脚本沙箱所需功能。")
            }
            val parameters = IsolateStartupParameters().apply {
                setMaxHeapSizeBytes(48L * 1024 * 1024)
                setMaxEvaluationReturnSizeBytes(64 * 1024)
            }
            sandbox.createIsolate(parameters).use { isolate ->
                val runtime = context.assets.open("project-shell/runtime.js").bufferedReader().use { it.readText() }
                isolate.evaluateJavaScriptAsync("$runtime\n;\"ready\";").awaitProjectSandboxFuture()
                val command = "runAahProjectScript(${projectSandboxString(script)}, ${projectSandboxString(input)})"
                val result = Json.parseToJsonElement(isolate.evaluateJavaScriptAsync(command).awaitProjectSandboxFuture()).jsonObject
                val exit = requireNotNull((result["exit"] as? JsonPrimitive)?.intOrNull).coerceIn(0, 255)
                val output = (result["stdout"] as? JsonPrimitive)?.content.orEmpty().take(MAX_SHELL_OUTPUT_CHARS)
                val error = (result["stderr"] as? JsonPrimitive)?.content.orEmpty().take(MAX_SHELL_OUTPUT_CHARS)
                val truncated = (result["truncated"] as? JsonPrimitive)?.booleanOrNull == true
                shellResult(exit, output, error, truncated)
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        shellResult(125, error = "脚本沙箱执行失败或达到资源上限。")
    }
}

internal suspend fun <T> withProjectSandbox(context: Context, block: suspend (JavaScriptSandbox) -> T): T =
    projectSandboxLock.withLock {
        connectProjectSandbox(context.applicationContext).use { sandbox -> block(sandbox) }
    }

private suspend fun connectProjectSandbox(context: Context): JavaScriptSandbox {
    // JavaScriptEngine allows one connection per app. Drain an interrupted bind before retrying.
    abandonedConnection?.await()
    abandonedConnection = null
    val cleanedUp = CompletableDeferred<Unit>()
    val future = JavaScriptSandbox.createConnectedInstanceAsync(context)
    return try {
        future.awaitProjectSandboxFuture(
            onUndelivered = { sandbox ->
                try { sandbox.close() } finally { cleanedUp.complete(Unit) }
            },
            onFailure = { cleanedUp.complete(Unit) },
        )
    } catch (cancelled: CancellationException) {
        abandonedConnection = cleanedUp
        throw cancelled
    }
}

internal fun projectSandboxString(value: String) = JsonPrimitive(value).toString()
    .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

internal fun shellResult(exit: Int, output: String = "", error: String = "", truncated: Boolean = false) = ProjectScriptResult(buildString {
    appendLine("exit=$exit")
    appendLine("stdout:")
    appendLine(output)
    appendLine("stderr:")
    append(error)
    if (truncated) append("\n[输出已截断]")
}, exit)

internal suspend fun <T : Any> ListenableFuture<T>.awaitProjectSandboxFuture(
    onUndelivered: (T) -> Unit = {},
    onFailure: () -> Unit = {},
): T =
    suspendCancellableCoroutine { continuation ->
        addListener({
            val result = try {
                get()
            } catch (error: Exception) {
                onFailure()
                continuation.resumeWithException(if (error is ExecutionException) error.cause ?: error else error)
                return@addListener
            }
            continuation.resume(result) { _, value, _ -> onUndelivered(value) }
        }, Executor { it.run() })
    }
