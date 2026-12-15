package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LargeSceneRegressionTest {
    @Test fun largeHtmlSurvivesToolLimitsAndHistoryCompactionWithoutRewritingTheFile() = runBlocking {
        val path = "app/src/main/assets/index.html"
        val marker = "<!--next-->"
        // Each edit fits 48 KiB. Quoting the JSON arguments again in a Responses request takes more.
        val part = """<i title="星🌌">\</i>""".repeat(2_000)
        val first = call("start", "write_file") { put("path", path); put("content", "<html>$part$marker</html>") }
        fun append(index: Int) = call("part$index", "replace_in_file") {
            put("path", path)
            put("old_text", marker)
            put("new_text", if (index == 8) "$part\n完成" else part + marker)
        }
        val script = call("check", "run_project_script") { put("path", path); put("script", "wc -c") }
        val workflow = call("stage", "project_workflow") {
            put("script", "() => ({calls:[{name:'list_files',arguments:{}}],state:'文'.repeat(6000)})")
        }
        val read = call("verify", "read_project_lines") { put("path", path); put("first_line", 2) }
        val replies = buildList {
            add(JsonArray(listOf(first)))
            for (i in 2..7) add(JsonArray(listOf(append(i))))
            add(JsonArray(listOf(script)))
            add(JsonArray(listOf(workflow)))
            add(JsonArray(listOf(append(8))))
            add(JsonArray(listOf(first, read))) // Replayed after the original call leaves the window.
            add(JsonArray(listOf(aahTestMessage("已核对结尾"))))
        }
        val names = EngineSession.toolNames(TaskMode.PROJECT, enableProjectScripts = true) + "project_workflow"
        val limit = EngineSession.writeFileLimit(names)
        val prompt = "分段写入星空页面，核对结尾"
        val dispatched = mutableListOf<String>()
        var html = ""
        // Keep the real argument checks and approval gate; use memory instead of an Android document provider.
        val tools = object : SampleTools {
            override fun writeFile(path: String, content: String): String {
                assertTrue(content.toByteArray().size <= limit)
                html = content
                return "saved"
            }
            override fun replaceInFile(path: String, old: String, new: String): String {
                assertTrue(new.toByteArray().size <= limit)
                assertTrue(old in html)
                html = html.replace(old, new)
                return "updated"
            }
            override suspend fun runScript(script: String, path: String): String {
                requireProjectScriptInput(html)
                error("Oversized script input accepted")
            }
            override fun readProjectLines(path: String, firstLine: Int) = ProjectTextReader(html.byteInputStream()).use {
                it.readPage(ProjectTextPosition(firstLine), 10_000, 100).content
            }
        }
        val project = EngineSession.workflowDispatch(TaskMode.PROJECT, tools,
            enableProjectScripts = true, enableGradleJobs = false, extensionTools = emptyList(),
            gate = ProjectToolCoordinator().actor(), log = {}, onToolResult = { _, _, _ -> }, authorize = { _, _ -> })
        val turn = AgentTurn(
            "fixture", TaskMode.PROJECT, aahProjectInstructions(TaskMode.PROJECT, names), prompt,
            names.map { extensionTool(it, "fixture") { error("unused") }.spec() }, emptyList(), null,
            accepts = { name, _ -> name in names },
            dispatch = { name, args ->
                dispatched += name
                try {
                    val output = if (name != "project_workflow") project(name, args) else {
                        // Emulate the isolate returning a stage with oversized state, not a final preview.
                        runStudioWorkflow(args.getValue("script").jsonPrimitive.content, setOf("list_files"),
                            { _, _ -> error("Oversized stage dispatched") }) { _, _ ->
                            """{"calls":[{"name":"list_files","arguments":{}}],"state":"${"文".repeat(6_000)}"}"""
                        }
                    }
                    receipt(true, output)
                } catch (failure: WorkflowToolFailure) {
                    receipt(false, failure.message.orEmpty())
                } catch (rejected: IllegalArgumentException) {
                    receipt(false, rejected.message.orEmpty())
                }
            },
        )
        var requests = 0
        val outcome = AahEngine { payload ->
            val bytes = payload.toString().toByteArray().size
            assertTrue("Request ${requests + 1}: $bytes bytes", bytes <= 512 * 1024)
            val input = payload.getValue("input").jsonArray.map { it.jsonObject }
            assertTrue(input.any { it["role"] == JsonPrimitive("user") && prompt in it.toString() })
            fun ids(type: String) = input.filter { it["type"] == JsonPrimitive(type) }.map { it.getValue("call_id") }
            assertEquals(ids("function_call"), ids("function_call_output"))
            fun result(id: String) = input.single { "output" in it && it["call_id"] == JsonPrimitive(id) }
                .getValue("output").jsonPrimitive.content
            when (requests) {
                8 -> assertTrue(result("check").startsWith("Tool failed\n") && "48 KiB" in result("check"))
                9 -> assertTrue(result("stage").startsWith("Tool failed\n") && "16384" in result("stage"))
                10 -> assertTrue(JsonPrimitive("start") !in ids("function_call"))
                11 -> assertEquals("完成</html>", result("verify"))
            }
            replies[requests++]
        }.run(turn)
        assertEquals(RunResult("completed", "已核对结尾"), outcome)
        assertEquals(replies.size, requests)
        assertEquals(listOf("write_file") + List(6) { "replace_in_file" } +
            listOf("run_project_script", "project_workflow", "replace_in_file", "read_project_lines"), dispatched)
        assertTrue(html == "<html>${part.repeat(8)}\n完成</html>")
    }

    private fun call(id: String, name: String, args: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("type", "function_call")
        put("name", name)
        put("call_id", id)
        put("arguments", buildJsonObject(args).toString())
    }

    private fun receipt(success: Boolean, text: String) = buildJsonObject {
        put("success", success)
        put("contentItems", buildJsonArray { add(buildJsonObject { put("type", "inputText"); put("text", text) }) })
    }
}
