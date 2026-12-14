package dev.aah.lab

import java.io.IOException
import kotlinx.serialization.json.JsonObject

/** A single model task. Tool implementations, approvals and durable state stay with Studio. */
internal fun interface AgentEngine {
    suspend fun run(turn: AgentTurn): RunResult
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
)

internal class AahRequestFailure(val status: Int) : IOException("模型请求失败（HTTP $status）")
