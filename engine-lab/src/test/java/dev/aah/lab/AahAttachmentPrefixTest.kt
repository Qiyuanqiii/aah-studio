package dev.aah.lab

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AahAttachmentPrefixTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = "content://fixture/tree/one"
    private val prompt = "Inspect the chosen attachment."
    private fun snapshots(): List<StudioProjectAttachment> {
        val archive = ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                for (name in listOf("one.md", "two.md")) {
                    zip.putNextEntry(ZipEntry(name)); zip.write("archive only".toByteArray()); zip.closeEntry()
                }
            }
        }.toByteArray()
        return listOf(
            StudioProjectAttachment.importSnapshot(owner, "private.txt", "text only".byteInputStream(), temp.root),
            StudioProjectAttachment.importSnapshot(owner, "private.zip", archive.inputStream(), temp.root),
        )
    }
    private fun requests(file: StudioProjectAttachment, task: String = prompt): Pair<JsonObject, JsonObject> {
        val tools = file.tools { error("rendering must not read an attachment") }
        val names = tools.map { it.name }.toSet()
        val turn = AgentTurn("fixture", TaskMode.PROJECT, "stable rules", task, tools.map { it.spec() },
            emptyList(), null, accepts = { _, _ -> false }, dispatch = { _, _ -> error("render only") })
        val direct = AahResponses(turn).request()
        return direct to Json.parseToJsonElement(chatGptRequest(direct, "fixture", names)).jsonObject
    }

    @Test fun distinctAttachmentTypesHaveTheSameDirectAndPlanToolDefinitions() = runBlocking {
        val (text, zip) = snapshots()
        assertNotEquals(text.reference, zip.reference)
        val (directA, planA) = requests(text)
        val (directB, planB) = requests(zip)
        assertEquals(directA.getValue("tools").toString(), directB.getValue("tools").toString())
        assertEquals(planA.getValue("tools").toString(), planB.getValue("tools").toString())
        val tools = zip.tools {}
        val list = tools.single { it.name == LIST_ATTACHMENT_ENTRIES }
        val catalog = Json.parseToJsonElement(list.execute(JsonObject(emptyMap()))).jsonObject
        val id = catalog.getValue("entries").jsonArray.first().jsonObject.getValue("reference").jsonPrimitive.content
        assertTrue(id.startsWith(zip.reference + "/"))
        assertThrows(StudioAttachmentException::class.java) { text.read(id, 1) }
        Unit
    }

    @Test fun onlyTheCurrentTurnCarriesTheTemporaryFactsWithoutChangingTheParentsTask() {
        for (file in snapshots()) {
            val note = file.modelMetadata()
            val allowed = setOf(LIST_ATTACHMENT_ENTRIES, READ_ATTACHMENT_TEXT)
            val active = studioAttachmentTurnPrompt(prompt, note, allowed)
            assertTrue(active.startsWith(prompt))
            assertEquals(prompt, studioAttachmentTurnPrompt(prompt, null, allowed))
            assertEquals(prompt, studioAttachmentTurnPrompt(prompt, note, emptySet()))
            val (direct, plan) = requests(file, active)
            for (request in listOf(direct, plan)) {
                assertFalse(file.reference in request.getValue("tools").toString())
                val users = request.getValue("input").jsonArray.map { it.jsonObject }.filter { it["role"] == JsonPrimitive("user") }
                assertEquals(1, users.size)
                assertTrue(note in users.single().toString())
                for (secret in listOf(owner, file.displayName, "archive only", "text only")) assertFalse(secret in request.toString())
            }
        }
    }
}
