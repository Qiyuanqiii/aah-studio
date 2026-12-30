package dev.aah.lab

import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/** A single model task. Tool implementations, approvals and durable state stay with Studio. */
internal fun interface AgentEngine {
    suspend fun run(turn: AgentTurn): RunResult
}

/** The current engine turn stopped, but Studio can retain the task for an explicit resume. */
internal class EngineTurnInterrupted(message: String) : IOException(message)

internal suspend fun AgentEngine.runTurn(
    kind: AgentEngineKind,
    turn: AgentTurn,
    timeoutMillis: Long = turn.mode.timeoutMillis,
): RunResult {
    // Consume only this turn's deadline. A caller or nested tool may have its own timeout.
    val result = withTimeoutOrNull(timeoutMillis) { this@runTurn.run(turn) }
    if (result != null) return result
    currentCoroutineContext().ensureActive()
    val message = "${kind.title} 回合超时"
    turn.log(message)
    throw EngineTurnInterrupted(message)
}

internal class AgentTurn(
    val model: String,
    val mode: TaskMode,
    val instructions: String,
    val prompt: String,
    val tools: List<JsonObject>,
    val restoredItems: List<JsonObject>,
    val imageInput: String?,
    val accepts: (String, JsonObject) -> Boolean,
    val dispatch: suspend (String, JsonObject) -> JsonObject,
    // Studio's device observation at turn start. Never derived from tool output or repository text.
    val projectPreflight: String? = null,
    val replayProjectCheckpoints: Boolean = false,
    val allowTransportContinuation: (() -> Boolean)? = null,
    val prepareOutputContinuation: (() -> Boolean)? = null,
    val continueRepair: (() -> String?)? = null,
    val log: (String) -> Unit = {},
    // Advisory upper bound including the next request. Only the provider reserves quota.
    val remainingRequests: (() -> Int)? = null,
    // Studio-only user input from an explicit change to this same active task.
    val currentUserAdjustment: (() -> String?)? = null,
)

/** One engine invocation's delivery bookkeeping. The persisted host restriction is independent. */
internal class UserAdjustmentDelivery(private val current: (() -> String?)?) {
    private var delivered: String? = null

    fun pending(): String? = current?.invoke()?.takeIf { it != delivered }

    fun delivered(text: String?) {
        if (text != null) delivered = text
    }
}

internal const val MAX_MODEL_REQUEST_BYTES = 512 * 1024

internal class AahRequestFailure(
    val status: Int,
    detail: String = "模型请求失败（HTTP $status）",
    // Present only for local serialization, before quota reservation or an HTTP call.
    val localInputLimit: Int? = null,
    // Required history can itself be too large, with no smaller budget to try.
    val localInputTooLarge: Boolean = localInputLimit != null,
    val projectedBudget: ProjectedInputBudget? = null,
) : IOException(detail)
