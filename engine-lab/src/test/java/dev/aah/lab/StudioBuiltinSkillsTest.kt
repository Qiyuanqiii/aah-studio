package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioBuiltinSkillsTest {
    private val empty = JsonObject(emptyMap())
    private val slugs = listOf(
        "android-build", "compose-ui", "git-review", "junit-regression", "offline-svg", "project-edits", "ui-check",
    )

    @Test fun codingSessionWithoutProjectListsMetadataAndReadsEveryPackagedGuideThroughTheGate() = runBlocking {
        val extensions = StudioExtensionTools(
            StudioExtensionSettings(), ProviderSettings("https://example.invalid", "fixture", "unused"), null,
        )
        val tools = extensions.tools()
        assertEquals(listOf("list_skills", "read_skill"), tools.map { it.name })
        val approvals = mutableListOf<String>()
        val dispatch = makeDispatch(tools, TaskMode.CODE) { name, args ->
            assertEquals(ApprovalDecision.ASK, ToolApprovalPolicy.evaluate(ApprovalMode.REQUEST, name, args))
            approvals += name
        }
        val page = parseStudioJsonObject(dispatch("list_skills", empty))
        assertEquals(JsonPrimitive(true), page["untrusted"])
        assertFalse("next_after" in page)
        val entries = page.skills()
        assertEquals(slugs.map { "builtin:$it" }, entries.map { it.toolString("name") })
        for ((slug, entry) in slugs.zip(entries)) {
            assertEquals("builtin", entry.toolString("source"))
            assertEquals("builtin://skills/$slug/SKILL.md", entry.toolString("path"))
            assertFalse("content" in entry)
            val name = entry.requiredToolString("name")
            assertFalse(validStudioSkillName(name))
            assertTrue(name in tools.single { it.name == "read_skill" }.description)
            val read = parseStudioJsonObject(dispatch("read_skill", named(name)))
            assertEquals(entry["path"], read["path"])
            assertEquals(entry["source"], read["source"])
            assertEquals(JsonPrimitive(true), read["untrusted"])
            assertFalse("next_line" in read)
            val content = read.requiredToolString("content")
            assertEquals(entry.requiredToolString("description"), studioSkillDescription(content, slug))
            assertTrue(content.lines().any { it.startsWith("# ") })
            assertTrue(tools.none { content in it.description || content in it.inputSchema.toString() })
        }
        assertEquals(listOf("list_skills") + List(slugs.size) { "read_skill" }, approvals)
        extensions.close()
    }

    @Test fun projectSkillsWithMatchingSlugsRemainAccessibleAndKeepTheirOwnCursors() = runBlocking {
        val name = "git-review"
        val path = ".agents/skills/$name/SKILL.md"
        val calls = mutableListOf<String?>()
        val tools = studioSkillTools(
            listProject = { after ->
                calls += after
                when (after) {
                    null -> StudioSkillCatalog(listOf(StudioSkill(name, path, "local guide")), "invalid-skill", 1)
                    "invalid-skill" -> StudioSkillCatalog(emptyList(), "more-invalid", 20)
                    "more-invalid" -> StudioSkillCatalog(listOf(StudioSkill("z", ".dsh/skills/z/SKILL.md", "end")), null, 0)
                    else -> error("unexpected cursor")
                }
            },
            readProject = { requested, start ->
                assertEquals(name, requested)
                assertEquals(ProjectTextPosition(2, 3), start)
                path to ProjectTextPage("project text", ProjectTextPosition(4, 5))
            },
        )
        val dispatch = makeDispatch(tools)
        val first = parseStudioJsonObject(dispatch("list_skills", empty))
        assertEquals(slugs.map { "builtin:$it" } + name, first.skills().map { it.toolString("name") })
        assertEquals("project", first.skills().last().toolString("source"))
        assertEquals(JsonPrimitive(1), first["skipped"])
        val skipped = parseStudioJsonObject(dispatch("list_skills", after(first)))
        assertTrue(skipped.skills().isEmpty())
        assertEquals(JsonPrimitive(20), skipped["skipped"])
        val last = parseStudioJsonObject(dispatch("list_skills", after(skipped)))
        assertEquals("z", last.skills().single().toolString("name"))
        assertFalse("next_after" in last)
        assertEquals(listOf(null, "invalid-skill", "more-invalid"), calls)
        val local = parseStudioJsonObject(dispatch("read_skill", buildJsonObject {
            put("name", name); put("line", 2); put("column", 3)
        }))
        assertEquals("project", local.toolString("source"))
        assertEquals(path, local.toolString("path"))
        assertEquals("project text", local.toolString("content"))
        assertEquals(JsonPrimitive(true), local["untrusted"])
        assertEquals(JsonPrimitive(4), local["next_line"])
        assertEquals(JsonPrimitive(5), local["next_column"])
        val bundled = parseStudioJsonObject(dispatch("read_skill", named("builtin:$name")))
        assertEquals("builtin", bundled.toolString("source"))
        assertTrue(bundled.requiredToolString("content").contains("git_diff"))
    }

    @Test fun bundledReadsUseOneBasedPositionsAndNeverFallBackToProjectFiles() = runBlocking {
        val dispatch = makeDispatch(studioSkillTools(
            listProject = { error("unexpected project listing") },
            readProject = { _, _ -> error("unexpected project read") },
        ))
        fun position(line: Int, column: Int) = buildJsonObject {
            put("name", "builtin:offline-svg"); put("line", line); put("column", column)
        }
        val part = parseStudioJsonObject(dispatch("read_skill", position(2, 7)))
        assertTrue(part.requiredToolString("content").startsWith("offline-svg"))
        for (args in listOf(position(0, 1), position(1, 0), named("builtin:missing"), named("builtin:../SKILL.md"))) {
            val failure = assertThrows(WorkflowToolFailure::class.java) { runBlocking { dispatch("read_skill", args) } }
            assertFalse(failure.message.orEmpty().contains("unexpected"))
        }
        val none = makeDispatch(studioSkillTools(null))
        assertThrows(WorkflowToolFailure::class.java) { runBlocking { none("read_skill", named("offline-svg")) } }
        assertThrows(WorkflowToolFailure::class.java) {
            runBlocking { none("list_skills", buildJsonObject { put("after", "builtin:offline-svg") }) }
        }
        Unit
    }

    @Test fun denialPropagatesWithoutLoadingProjectData() {
        val tools = studioSkillTools(
            listProject = { error("must not scan") },
            readProject = { _, _ -> error("must not read") },
        )
        for (tool in tools) {
            val dispatch = makeDispatch(tools) { _, _ -> throw ToolApprovalDenied("declined") }
            val args = if (tool.name == "list_skills") empty else named("builtin:android-build")
            assertThrows(ToolApprovalDenied::class.java) { runBlocking { dispatch(tool.name, args) } }
        }
    }

    @Test fun fullMixedPageSurvivesTheWorkflowResultBudgetWithItsCursor() = runBlocking {
        val skills = List(20) { i ->
            val name = i.toString().padStart(64, 'ａ')
            StudioSkill(name, ".agents/skills/$name/SKILL.md", "长文🧪".repeat(200))
        }
        val tools = studioSkillTools(
            listProject = { StudioSkillCatalog(skills, skills.last().name, 0) },
            readProject = { _, _ -> error("unexpected read") },
        )
        val result = runStudioWorkflow("fixture", setOf("list_skills"), makeDispatch(tools)) { _, input ->
            if (input["stage"] == JsonPrimitive(0)) """{"calls":[{"name":"list_skills","arguments":{}}]}"""
            else buildJsonObject { put("done", input.getValue("results").jsonArray.single()) }.toString()
        }
        val item = Json.parseToJsonElement(result).jsonObject
        assertEquals(JsonPrimitive(false), item["truncated"])
        val catalog = parseStudioJsonObject(item.requiredToolString("text"))
        assertEquals(skills.last().name, catalog.toolString("next_after"))
        assertEquals(slugs.size + skills.size, catalog.skills().size)
        assertTrue(catalog.skills().all { !it.toolString("description").isNullOrBlank() })
    }

    @Test fun workflowReadsWholeSkillAcrossEscapedByteAndLineBoundaries() = runBlocking {
        val name = "lint-guide"
        val path = ".agents/skills/$name/SKILL.md"
        val header = "---\nname: lint-guide\ndescription: local guide\n---\n"
        // Before byte-aware paging the first 200 lines needed 12,289 bytes including the source and cursor.
        val nearLimit = header + ("界".repeat(18) + "\n").repeat(195) + "文".repeat(323) + "\nSecond page"
        val escaped = "\uFEFF" + header + "📌\"\\\t\u000C".repeat(1800) + "\r\n" + "结尾\r".repeat(201)
        for (content in listOf(nearLimit, header + "文".repeat(5000), escaped)) {
            val dispatch = makeDispatch(studioSkillTools(
                listProject = { error("unexpected listing") },
                readProject = { _, first ->
                    path to ProjectTextReader(content.byteInputStream()).use { it.readPage(first, 6_000, 200) }
                },
            ))
            var args = named(name)
            val seen = mutableSetOf<JsonObject>()
            val actual = StringBuilder()
            while (true) {
                assertTrue(seen.add(args) && seen.size <= 12)
                val result = runStudioWorkflow("fixture", setOf("read_skill"), dispatch) { _, input ->
                    if (input["stage"] == JsonPrimitive(0)) """{"calls":[{"name":"read_skill","arguments":$args}]}"""
                    else buildJsonObject { put("done", input.getValue("results").jsonArray.single()) }.toString()
                }
                val item = Json.parseToJsonElement(result).jsonObject
                assertEquals(JsonPrimitive(false), item["truncated"])
                assertTrue(item.getValue("text").toString().toByteArray().size - 2 <= 12 * 1024)
                val page = parseStudioJsonObject(item.requiredToolString("text"))
                assertEquals("project", page.toolString("source"))
                assertEquals(path, page.toolString("path"))
                assertEquals(JsonPrimitive(true), page["untrusted"])
                actual.append(page.getValue("content").jsonPrimitive.content)
                if ("next_line" !in page) break
                args = buildJsonObject {
                    put("name", name)
                    put("line", page.getValue("next_line"))
                    put("column", page.getValue("next_column"))
                }
            }
            assertTrue(seen.size > 1)
            assertEquals(content, actual.toString())
        }
    }

    private fun makeDispatch(
        tools: List<AgentExtensionTool>, mode: TaskMode = TaskMode.PROJECT,
        authorize: suspend (String, JsonObject) -> Unit = { _, _ -> },
    ) = EngineSession.workflowDispatch(
        mode, object : SampleTools {}, enableProjectScripts = false, enableGradleJobs = false, extensionTools = tools,
        gate = ProjectToolCoordinator().actor(), log = {}, onToolResult = { _, _, _ -> }, authorize = authorize,
    )

    private fun JsonObject.skills() = getValue("skills").jsonArray.map { it.jsonObject }
    private fun named(name: String) = buildJsonObject { put("name", name) }
    private fun after(page: JsonObject) = buildJsonObject { put("after", page.requiredToolString("next_after")) }
}
