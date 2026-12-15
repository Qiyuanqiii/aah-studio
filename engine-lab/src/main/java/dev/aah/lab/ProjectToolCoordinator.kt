package dev.aah.lab

import dev.aah.lab.compiler.DeviceCompiler
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class ProjectFileChanged(path: String) : IllegalStateException("本轮已有其他任务写入 $path，请重新读取后再写入。")

/** One project and approval UI are shared by the parent and its children. */
internal class ProjectToolCoordinator(
    private val onSourceChange: (confirmed: Boolean) -> Unit = {},
    private val onProjectTest: (String) -> Unit = {},
    private val unchangedWrite: (String, JsonObject) -> Boolean = { _, _ -> false },
) {
    private val mutex = Mutex()
    private val revision = mutableMapOf<String, Int>()
    private var denial: ToolApprovalDenied? = null

    fun actor(): AgentToolGate {
        val seen = mutableMapOf<String, Int>()
        return AgentToolGate { name, args, approve, action ->
            mutex.withLock {
                denial?.let { throw it }
                val path = (args["path"] as? JsonPrimitive)?.content
                if (name == "write_file" && path != null &&
                    revision.getOrDefault(path, 0) > seen.getOrDefault(path, 0)
                ) throw ProjectFileChanged(path)

                val written = when (name) {
                    "write_file", "replace_in_file" -> path
                    "patch_source" -> DeviceCompiler.SOURCE_PATH
                    else -> null
                }
                var dispatched = false
                val result = try {
                    approve()
                    currentCoroutineContext().ensureActive()
                    dispatched = true
                    action()
                } catch (denied: ToolApprovalDenied) {
                    denial = denied
                    throw denied
                } catch (changed: StudioTaskScopeChanged) {
                    // The host withdrew authorization before the tool performed any work.
                    throw changed
                } catch (error: Exception) {
                    if (dispatched && name == "test_project") onProjectTest("")
                    // A document provider can report an error after writing part of a file.
                    if (written != null && dispatched) markChanged(written)
                    if (dispatched && (written != null || name == "apply_project_patch") &&
                        error !is IllegalArgumentException) onSourceChange(false)
                    throw error
                }
                when (name) {
                    "test_project" -> onProjectTest(result)
                    "read_file", "read_project_lines" -> if (path != null) seen[path] = revision.getOrDefault(path, 0)
                    "read_source" -> {
                        seen[DeviceCompiler.SOURCE_PATH] = revision.getOrDefault(DeviceCompiler.SOURCE_PATH, 0)
                        seen[DeviceCompiler.TEST_PATH] = revision.getOrDefault(DeviceCompiler.TEST_PATH, 0)
                    }
                    "apply_project_patch" -> {
                        val patch = Json.parseToJsonElement(result) as JsonObject
                        val changed = (patch["changed"] as? JsonArray).orEmpty()
                        changed.forEach { item ->
                            val changedPath = (item as JsonPrimitive).content
                            seen[changedPath] = markChanged(changedPath)
                        }
                        val failure = patch["failure"] as? JsonObject
                        val uncertain = failure?.get("may_have_changed") == JsonPrimitive(true)
                        if (uncertain) markChanged((requireNotNull(failure).getValue("path") as JsonPrimitive).content)
                        // A partial patch reports success=false. Invalidate before another
                        // actor can build, present or submit tests for the next revision.
                        if (changed.isNotEmpty() || uncertain) onSourceChange(changed.isNotEmpty())
                    }
                    else -> if (written != null && !unchangedWrite(name, args)) {
                        seen[written] = markChanged(written)
                        onSourceChange(true)
                    }
                }
                result
            }
        }
    }

    private fun markChanged(path: String): Int = (revision.getOrDefault(path, 0) + 1).also { revision[path] = it }
}
