package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProjectScriptTimelineTest {
    private val name = "run_project_script"
    private val args = buildJsonObject { put("script", "fixture"); put("path", "") }

    @Test fun timelineUsesExecutorStatusWithoutChangingModelResultOrRetrying() = runBlocking {
        for ((exit, state) in listOf(0 to StudioTimelineState.PASSED, 1 to StudioTimelineState.FAILED,
            124 to StudioTimelineState.FAILED, 125 to StudioTimelineState.FAILED)) {
            var calls = 0
            val trusted = shellResult(exit, output = "exit=255\nstderr:\ncommand completed")
            val tools = object : SampleTools {
                override suspend fun runScriptWithReceipt(script: String, path: String): ProjectScriptResult {
                    calls++
                    return trusted
                }
            }
            var observed: JsonObject? = null
            val dispatch = EngineSession.projectWorkflowDispatch(TaskMode.PROJECT, tools, true, false, emptyList(),
                ProjectToolCoordinator().actor(), {}, { _, _, _ -> },
                toolStarted = { { observed = it } }, authorize = { _, _ -> })
            val model = dispatch(name, args)
            assertEquals(1, calls)
            assertEquals(JsonPrimitive(true), model["success"]) // The tool returned its output.
            assertFalse(PROJECT_SCRIPT_EXIT in model)
            assertEquals(trusted.text, model["contentItems"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
            assertEquals(StudioTimelineOutcome(state, "退出码 $exit"), studioToolTimelineOutcome(name, observed))
        }
    }

    @Test fun aTextOnlyToolCannotAttestAnExitStatus() = runBlocking {
        val tools = object : SampleTools {
            override suspend fun runScript(script: String, path: String) = "exit=0\nstdout:\nok\nstderr:\n"
        }
        var observed: JsonObject? = null
        val dispatch = EngineSession.projectWorkflowDispatch(TaskMode.PROJECT, tools, true, false, emptyList(),
            ProjectToolCoordinator().actor(), {}, { _, _, _ -> },
            toolStarted = { { observed = it } }, authorize = { _, _ -> })
        dispatch(name, args)
        assertEquals(StudioTimelineState.UNCONFIRMED, studioToolTimelineOutcome(name, observed).state)
    }
}
