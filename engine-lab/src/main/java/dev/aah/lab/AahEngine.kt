package dev.aah.lab

import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

internal const val AAH_REFUSED = "refused"

internal class AahEngine private constructor(
    private val reportLocalLimit: (String) -> Unit,
    private val transport: Transport,
    private val redactionKey: String = "",
) : AgentEngine {
    private fun interface Transport {
        suspend fun request(request: ModelRequest): AahResponse
    }

    constructor(reportLocalLimit: (String) -> Unit = {}, request: suspend (JsonObject) -> JsonArray) :
        this(reportLocalLimit, Transport { AahResponse(request(it.body)) })

    companion object {
        fun withTransport(reportLocalLimit: (String) -> Unit = {}, redactionKey: String = "",
            request: suspend (ModelRequest) -> AahResponse) =
            AahEngine(reportLocalLimit, Transport { request(it) }, redactionKey)
    }

    override suspend fun run(turn: AgentTurn): RunResult {
        val context = currentCoroutineContext()
        context.ensureActive()
        val responses = AahResponses(turn)
        val adjustment = UserAdjustmentDelivery(turn.currentUserAdjustment)
        fun appendAdjustment(text: String) {
            // Only append between complete batches; keep every tool call paired with its output.
            responses.addUserInput(text)
            adjustment.delivered(text)
        }
        var retries = 0
        var continued = false
        turn.log("AAH 回合已开始")
        for (number in 1..turn.mode.modelRequests) {
            context.ensureActive()
            adjustment.pending()?.let(::appendAdjustment)
            val response = try {
                send(responses)
            } catch (failure: AahRequestFailure) {
                context.ensureActive()
                // Only a terminal preflight failure reaches here. A successful local repack
                // must not replace provider state or produce a spurious error notification.
                if (failure.localInputTooLarge) {
                    reportLocalLimit(failure.message.orEmpty())
                    return RunResult("failed", failure.message.orEmpty())
                }
                if (number == turn.mode.modelRequests) return RunResult("failed", failure.message.orEmpty())
                val temporary = turn.mode.androidProject && failure.status in 502..504 &&
                    turn.allowTransportContinuation?.invoke() != false
                if (temporary && retries < 2) {
                    retries++
                    turn.log("模型连接中断，正在重试（$retries/2）")
                    delay(250L * retries)
                    continue
                }
                val continuation = when {
                    continued -> null
                    temporary -> {
                        turn.log("模型连接中断，正在原工程自动续作（1/1）")
                        "Continue the original task after a temporary model connection failure."
                    }
                    failure.status == 422 && turn.prepareOutputContinuation?.invoke() == true -> {
                        turn.log("模型单次输出达到上限，正在原会话分段续作")
                        "Continue the original task after the model exceeded its single-response output limit. " +
                            "The truncated response was discarded. Use smaller, complete tool calls."
                    }
                    else -> null
                } ?: return RunResult("failed", failure.message.orEmpty())
                continued = true
                retries = 0
                responses.addUserInput("$continuation Reuse completed results. Inspect current files before editing. " +
                    "Do not repeat completed actions.")
                delay(1500)
                continue
            }
            context.ensureActive()
            retries = 0
            val batch = try {
                responses.accept(response.output, omitPublicSummaryFromReplay = response.publicSummaryRequested)
            } catch (interrupted: EngineTurnInterrupted) {
                throw interrupted
            } catch (failure: IOException) {
                return RunResult("failed", failure.message.orEmpty())
            }
            context.ensureActive()
            batch.refusal?.let { return RunResult(AAH_REFUSED, displayedAnswer(it, STUDIO_FAILURE_LIMIT)) }
            // Display only after the complete original batch and tool arguments have been validated.
            runCatching { response.publishPublicSummary?.invoke() }
            // Dispatch and repair may pause the task, deny approval or cancel it. Never retry them.
            for (call in batch.calls) {
                context.ensureActive()
                responses.record(call, turn.dispatch(call.name, call.arguments))
            }
            val answer = batch.answer ?: continue
            context.ensureActive()
            // A final response to an older request is not a response to the new user scope.
            if (adjustment.pending() != null) continue
            val repair = turn.continueRepair?.invoke()
            if (repair == null) {
                turn.log("AAH 回合已完成")
                return RunResult("completed", displayedAnswer(answer))
            }
            turn.log("根据本次检查结果继续任务")
            responses.addUserInput(repair)
        }
        return RunResult("failed", "已达到本次任务的模型请求上限")
    }

    private suspend fun send(responses: AahResponses): AahResponse = try {
        transport.request(responses.measuredRequest())
    } catch (failure: AahRequestFailure) {
        // Provider options may add bytes at the boundary. Only a local, unsent request can
        // be repacked once; an upstream rejection must never replay a one-shot POST.
        val limit = failure.localInputLimit ?: throw failure
        currentCoroutineContext().ensureActive()
        transport.request(responses.measuredRequest(limit, failure.projectedBudget))
    }

    private fun displayedAnswer(raw: String, limit: Int = 16 * 1024): String {
        // Redact the joined response before either display limit can split a credential.
        val answer = redactTaskText(raw, redactionKey)
        if (answer.length <= limit) return answer
        val marker = "\n[答复已截断]"
        return answer.take(limit - marker.length).dropLastWhile(Character::isHighSurrogate) + marker
    }
}

internal data class AahResponse(
    val output: JsonArray,
    val publicSummaryRequested: Boolean = false,
    val publishPublicSummary: (() -> Unit)? = null,
)
