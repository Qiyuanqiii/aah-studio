package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StudioWorkflowDeviceTest {
    @Test fun onlyACompleteFinalValueCanBecomeAnExplicitPreview() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("projectWorkflowFixture") == "true")
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            var calls = 0
            val workflow = StudioWorkflowFixture.workflow(app) { _, _, _ ->
                calls++
                "index.html"
            }
            suspend fun execute(script: String) = withTimeout(30_000) {
                workflow.execute(JsonObject(mapOf("script" to JsonPrimitive(script))))
            }
            val output = execute("""
                ({stage}) => stage === 0
                    ? {calls: [{name: 'list_files', arguments: {}}]}
                    : {done: 'x'.repeat(511) + '🧪' + '文'.repeat(6000) + '🧪' + 'y'.repeat(511)}
            """.trimIndent())
            val preview = Json.parseToJsonElement(output).jsonObject
            assertEquals(JsonPrimitive(true), preview["truncated"])
            assertEquals(JsonPrimitive("x".repeat(511)), preview["previewStart"])
            assertEquals(JsonPrimitive("🧪" + "y".repeat(511)), preview["previewEnd"])
            assertTrue(output.toByteArray().size < 16 * 1024)
            for (script in listOf(
                "() => ({calls:[{name:'list_files', arguments:{}}], state:'文'.repeat(6000)})",
                "() => ({done:'文'.repeat(6000), calls:[{name:'list_files', arguments:{}}]})",
                "() => ({done:Array.from({length:32}).reduce(v => [v], '文'.repeat(6000))})",
            )) {
                val failure = runCatching { execute(script) }.exceptionOrNull()
                assertTrue(failure.toString(), "read_project_lines" in failure?.message.orEmpty())
            }
            assertEquals(1, calls)
        }
    }

    @Test fun javascriptSelectsAndSummarizesProjectSources() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("projectWorkflowFixture") == "true")
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val fixtures = mapOf(
                "src/Welcome.kt" to "class Welcome\nfun greeting() = \"你好 🧪\"\n",
                "src/Settings.kt" to "val preference = false\nfun label() = \"Settings\"\n",
            )
            val calls = mutableListOf<String>()
            val workflow = StudioWorkflowFixture.workflow(app) { name, arguments, _ ->
                calls += name
                when (name) {
                    "list_files" -> fixtures.keys.joinToString("\n")
                    "read_file" -> fixtures.getValue(arguments.getValue("path").jsonPrimitive.content)
                    else -> error("Unexpected project tool $name")
                }
            }
            val script = """
                ({stage, state, results}) => {
                    if (stage === 0) return {calls: [{name: 'list_files', arguments: {}}]};
                    if (stage === 1) {
                        const paths = results[0].text.split('\n');
                        return {state: paths, calls: paths.map(path => ({name: 'read_file', arguments: {path}}))};
                    }
                    return {done: results.map(({text}, i) => ({
                        path: state[i],
                        definition: text.split('\n').find(line => line.startsWith('fun ')),
                    }))};
                }
            """.trimIndent()
            val output = withTimeout(30_000) { workflow.execute(JsonObject(mapOf("script" to JsonPrimitive(script)))) }
            val definitions = Json.parseToJsonElement(output).jsonArray.map { it.jsonObject }
            assertEquals(listOf("list_files", "read_file", "read_file"), calls)
            assertEquals(fixtures.keys.toList(), definitions.map { it.getValue("path").jsonPrimitive.content })
            assertEquals(
                listOf("fun greeting() = \"你好 🧪\"", "fun label() = \"Settings\""),
                definitions.map { it.getValue("definition").jsonPrimitive.content },
            )
        }
    }
}
