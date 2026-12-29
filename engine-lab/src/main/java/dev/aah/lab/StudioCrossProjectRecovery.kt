package dev.aah.lab

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private fun StudioRun.pendingCrossProjectHold() = TaskHold(RunPhase.REVIEW,
        "操作可能只完成了一部分，不会自动重放。请核对工程更改和作业记录，取消原任务后仅提交剩余改动。\n" +
            pending.values.joinToString().take(200))

internal fun StudioRun.requireCrossProjectReceipts() {
    if (pending.isNotEmpty()) throw pendingCrossProjectHold()
}

/** Accept only the complete host patch receipt, never an exception message or the model envelope. */
internal fun patchProvesNoWrite(output: String): Boolean {
    val patch = try { Json.parseToJsonElement(output) as? JsonObject }
        catch (_: IllegalArgumentException) { null } ?: return false
    val failure = patch["failure"] as? JsonObject ?: return false
    val status = when (failure["kind"]) {
        JsonPrimitive("conflict") -> "conflict"
        JsonPrimitive("error") -> "failed"
        else -> return false
    }
    return patch["status"] == JsonPrimitive(status) && (patch["changed"] as? JsonArray)?.isEmpty() == true &&
        failure["may_have_changed"] == JsonPrimitive(false)
}

/** One instance per bound project dispatcher. An interruption leaves its durable entry intact. */
internal class StudioCrossProjectRecovery(
    private val execution: StudioTaskExecution,
    private val root: StudioProjectRoot,
) {
    private var admitted: String? = null
    private var noWrite = false

    fun gate(actor: AgentToolGate) = AgentToolGate { name, args, approve, action ->
        actor.invoke(name, args, approve, action).also { receipt ->
            if (name == "apply_project_patch") noWrite = patchProvesNoWrite(receipt)
        }
    }

    fun admit(name: String, args: JsonObject) {
        if (name !in crossProjectMutations) return
        execution.checkpoint { run ->
            run.requireCrossProjectReceipts()
            val revision = run.fact(crossProjectFact(root.id, "revision")).takeIf { name == "gradle_start_job" }
            val op = crossProjectOperationId(root, name, args, revision, run.receiptFormat)
            if (op in run.executed) throw TaskHold(RunPhase.REVIEW, "已拦截重复工程操作 · ${root.id.takeLast(8)} · $name")
            admitted = op
            noWrite = false
            run.copy(pending = run.pending + (op to "${root.id} · $name"))
        }
    }

    fun settle(name: String, success: Boolean, scopeChanged: Boolean) {
        val op = admitted ?: return
        execution.checkpoint { run ->
            val description = "${root.id} · $name"
            check(run.pending[op] == description)
            val receipt = when {
                success -> "$description · 已执行"
                scopeChanged -> "$description · 未执行（要求已更改）"
                name == "apply_project_patch" && noWrite -> "$description · 未写入，请回读后修正"
                else -> throw run.pendingCrossProjectHold()
            }
            run.copy(pending = run.pending - op,
                executed = if (success) run.executed + (op to receipt) else run.executed).note(receipt)
        }
        admitted = null
        noWrite = false
    }
}
