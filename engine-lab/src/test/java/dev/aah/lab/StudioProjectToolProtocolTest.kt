package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioProjectToolProtocolTest {
    @Test fun publishesOnlyBoundCapabilitiesWithTheOriginalArgumentSchema() {
        val original = spec("write_file", "path", "content")
        val protocol = protocol(listOf(
            original, spec("test_project"), spec("gradle_start_job", "operation"),
            spec("read_task_progress"), spec("web_search", "query"), spec("install_project_apk"),
        ))
        assertEquals(setOf("write_file", "test_project", "gradle_start_job", "read_task_progress"),
            protocol.specs.map { (it.getValue("name") as JsonPrimitive).content }.toSet())
        val write = protocol.schema("write_file")
        val before = original.getValue("inputSchema") as JsonObject
        val properties = write.getValue("properties") as JsonObject
        assertEquals(before.getValue("properties"), JsonObject(properties - "project_id"))
        assertEquals(listOf("path", "content", "project_id"), write.required())
        assertEquals(JsonPrimitive(false), write["additionalProperties"])
        assertEquals(listOf("primary", "secondary"), write.projectIds())
        assertEquals(listOf("primary"), protocol.schema("test_project").projectIds())
        assertEquals(listOf("secondary"), protocol.schema("gradle_start_job").projectIds())
        assertFalse("project_id" in protocol.schema("read_task_progress").required())
        assertTrue(protocol.instructions.contains("same project_id"))
    }

    @Test fun gitWritesCannotBeAdvertisedOrRoutedEvenIfAnEngineProvidesThem() {
        val writes = setOf("git_commit", "git_push")
        val protocol = protocol(writes.map { spec(it) }, writes)
        assertTrue(protocol.specs.isEmpty())
        assertTrue(crossProjectTools.intersect(writes).isEmpty())
        for (tool in writes) {
            assertNull(protocol.resolve(tool, arguments("project_id" to "primary")) { _, _ -> error("unexpected dispatch") })
        }
    }

    @Test fun missingOrManufacturedTargetsDoNotResolveOrReachAnArgumentValidator() {
        val protocol = protocol(listOf(spec("write_file", "path", "content"), spec("test_project"),
            spec("read_task_progress"), spec("install_project_apk")))
        val base = arguments("path" to "Same.kt", "content" to "new contents")
        var checks = 0
        val validate = { args: JsonObject, schema: JsonObject -> checks++; valid(args, schema) }
        assertNull(protocol.resolve("write_file", base, validate))
        assertNull(protocol.resolve("write_file", JsonObject(base + ("project_id" to JsonPrimitive("Same folder"))), validate))
        assertNull(protocol.resolve("write_file", JsonObject(base + ("project_id" to JsonPrimitive(12))), validate))
        assertNull(protocol.resolve("test_project", arguments("project_id" to "secondary"), validate))
        assertNull(protocol.resolve("install_project_apk", arguments("project_id" to "primary"), validate))
        assertNull(protocol.resolve("read_task_progress", arguments("project_id" to "primary"), validate))
        assertEquals(0, checks)
        val route = protocol.resolve("write_file", JsonObject(base + ("project_id" to JsonPrimitive("secondary"))), validate)
        assertEquals(StudioProjectToolProtocol.Route("secondary", base), route)
        assertEquals(1, checks)
        assertNull(protocol.resolve("write_file", arguments("project_id" to "primary", "path" to "Same.kt"), validate))
        assertNotNull(protocol.resolve("read_task_progress", arguments(), validate))
    }

    @Test fun eachBoundExecutorKeepsItsOwnReadWriteTestAndGitResults() = runBlocking {
        val names = listOf("read_file", "write_file", "git_status", "test_project")
        val protocol = protocol(listOf(spec("read_file", "path"), spec("write_file", "path", "content"),
            spec("git_status"), spec("test_project")), names.toSet())
        val events = mutableListOf<String>()
        val initial = mapOf("primary" to "primary source", "secondary" to "secondary source")
        val handlers = initial.mapValues { (id, source) ->
            val contents = mutableMapOf("Same.kt" to source)
            val bound = object : SampleTools {
                override fun readFile(path: String): String = contents.getValue(path)
                override fun writeFile(path: String, content: String): String {
                    contents[path] = content
                    return "Saved"
                }
                override fun gitStatus(): String = " M $id.kt\n"
                override suspend fun testProject(): String = buildJsonObject {
                    put("status", "passed")
                    put("tests_run", 1)
                    put("failures", 0)
                    put("diagnostics", contents.getValue("Same.kt"))
                }.toString()
            }
            EngineSession.projectWorkflowDispatch(TaskMode.PROJECT, bound, false, false, emptyList(),
                AgentToolGate { _, _, approve, action -> approve(); action() }, {},
                onToolResult = { tool, args, result ->
                    assertFalse("project_id" in args)
                    assertEquals(JsonPrimitive(true), result["success"])
                    events += "$id:result:$tool"
                },
                admitTool = { tool, _ -> events += "$id:admit:$tool" },
                restrictedTools = names.toSet(),
                authorize = { tool, _ -> events += "$id:approve:$tool" },
            )
        }
        suspend fun call(tool: String, id: String, vararg args: Pair<String, String>): String {
            val route = checkNotNull(protocol.resolve(tool, arguments("project_id" to id, *args), ::valid))
            val result = handlers.getValue(checkNotNull(route.projectId))(tool, route.arguments)
            return (((result.getValue("contentItems") as JsonArray).single() as JsonObject)["text"] as JsonPrimitive).content
        }
        assertEquals("primary source", call("read_file", "primary", "path" to "Same.kt"))
        assertEquals("secondary source", call("read_file", "secondary", "path" to "Same.kt"))
        call("write_file", "secondary", "path" to "Same.kt", "content" to "secondary changed")
        assertEquals("primary source", call("read_file", "primary", "path" to "Same.kt"))
        assertEquals("secondary changed", call("read_file", "secondary", "path" to "Same.kt"))
        assertTrue(call("test_project", "primary").contains("primary source"))
        assertNull(protocol.resolve("test_project", arguments("project_id" to "secondary"), ::valid))
        assertTrue(call("git_status", "secondary").contains("secondary.kt"))
        assertTrue(call("git_status", "primary").contains("primary.kt"))
        assertEquals(listOf("secondary:approve:write_file", "secondary:admit:write_file", "secondary:result:write_file"),
            events.filter { it.endsWith("write_file") })
        assertFalse(events.any { it.startsWith("secondary") && it.endsWith("test_project") })
    }

    @Test fun existingSingleProjectWorkflowStillUsesUnchangedArguments() = runBlocking {
        val dispatch = EngineSession.workflowDispatch(TaskMode.PROJECT, object : SampleTools {
            override fun readFile(path: String) = "read $path"
        }, false, false, emptyList(), AgentToolGate { _, _, approve, action -> approve(); action() }, {},
            onToolResult = { _, args, _ -> assertFalse("project_id" in args) }, authorize = { _, _ -> })
        assertEquals("read Same.kt", dispatch("read_file", arguments("path" to "Same.kt")))
    }

    private fun protocol(specs: List<JsonObject>, both: Set<String> = setOf("write_file")) = StudioProjectToolProtocol(
        // Same labels are legitimate, but IDs are unambiguous and schema order is stable.
        linkedMapOf("secondary" to "Same folder", "primary" to "Same folder"),
        mapOf("secondary" to both - "test_project" + "gradle_start_job" + "install_project_apk",
            "primary" to both + "test_project"),
        specs,
    )

    private fun spec(name: String, vararg fields: String) = buildJsonObject {
        put("name", name)
        put("description", "Test schema")
        put("inputSchema", buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                fields.forEach { put(it, buildJsonObject { put("type", "string") }) }
            })
            put("required", JsonArray(fields.map(::JsonPrimitive)))
            put("additionalProperties", false)
        })
    }

    private fun StudioProjectToolProtocol.schema(name: String) =
        specs.single { it["name"] == JsonPrimitive(name) }["inputSchema"] as JsonObject

    private fun JsonObject.required() = (getValue("required") as JsonArray).map { (it as JsonPrimitive).content }

    private fun JsonObject.projectIds(): List<String> {
        val property = (getValue("properties") as JsonObject).getValue("project_id") as JsonObject
        return (property.getValue("enum") as JsonArray).map { (it as JsonPrimitive).content }
    }

    private fun arguments(vararg pairs: Pair<String, String>) = buildJsonObject { pairs.forEach { (k, v) -> put(k, v) } }

    private fun valid(args: JsonObject, schema: JsonObject): Boolean = args.keys == schema.required().toSet() &&
        args.values.all { it is JsonPrimitive && it.isString }
}
