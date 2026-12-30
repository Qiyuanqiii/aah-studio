package dev.aah.lab

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioProjectAttachmentTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = "content://fixture/tree/selected-project"
    private val scope = StudioTaskScope(TaskMode.PROJECT, owner, "https://fixture.invalid", "fixture")
    private val empty = JsonObject(emptyMap())

    private fun snapshot(name: String, bytes: ByteArray) =
        StudioProjectAttachment.importSnapshot(owner, name, bytes.inputStream(), temp.root)
    private fun text(body: String) = snapshot("local-notes.md", body.toByteArray())
    private fun archive(files: Map<String, String>) = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            files.forEach { (path, body) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(body.toByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun JsonObject.entries() = getValue("entries").jsonArray.map { it.jsonObject }
    private fun StudioProjectAttachment.firstRef() = parseStudioJsonObject(list(0)).entries().first().requiredToolString("reference")

    @Test fun syntheticArchiveNameIsPresentationOnly() {
        val bytes = archive(mapOf("note.txt" to "Original text"))
        val named = StudioProjectAttachment.importSnapshot(owner, "已选文件", bytes.inputStream(), temp.root)
        val unnamed = StudioProjectAttachment.importSnapshot(owner, "已选文件", bytes.inputStream(), temp.root,
            synthesizedName = true)
        assertFalse(named.synthesizedName)
        assertTrue(unnamed.synthesizedName)
        assertEquals(named.displayName, unnamed.displayName)
        assertEquals(named.byteCount, unnamed.byteCount)
        assertEquals(named.isZip, unnamed.isZip)
        assertEquals(named.list(0).replace(named.reference, unnamed.reference), unnamed.list(0))
        assertEquals(named.read(named.firstRef(), 1).replace(named.reference, unnamed.reference),
            unnamed.read(unnamed.firstRef(), 1))
    }

    @Test fun serializedRequestExposesOnlyMetadataUntilSpecificReadsAreApproved() = runBlocking {
        val first = "chosen-page-sentinel"
        val last = "other-page-sentinel"
        val file = snapshot("private-bundle.zip", archive(mapOf(
            "notes/first.md" to first + "甲".repeat(25_000) + last,
            "notes/second.txt" to "other-entry-sentinel",
        )))
        val approvals = mutableListOf<String>()
        val tools = file.tools { assertTrue(approvals.isNotEmpty()) }
        val names = tools.map { it.name }.toSet()
        val turn = AgentTurn(
            "fixture", TaskMode.PROJECT, aahCodingInstructions(TaskMode.PROJECT, names),
            studioAttachmentTurnPrompt("Read one relevant page", file.modelMetadata(), names),
            tools.map { it.spec() }, emptyList(), null, accepts = { name, _ -> name in names },
            dispatch = { _, _ -> error("No model transport") },
        )
        val history = AahResponses(turn)
        val request = history.request().toString()
        assertTrue(file.reference in request && "ZIP" in request && request.toByteArray().size < 8 * 1024)
        for (hidden in listOf(owner, file.displayName, "notes/first.md", first, last, "other-entry-sentinel")) {
            assertFalse(hidden in request)
        }
        val bot = StudioTaskExecution(StudioTaskStore(temp.root.resolve("record.json")),
            StudioTaskRecord(scope, "Check notes", hasTurnAttachments = true))
        bot.start()
        var call: AahCall? = null
        val dispatch = EngineSession.workflowDispatch(TaskMode.PROJECT, object : SampleTools {}, false, false, tools,
            ProjectToolCoordinator().actor(), {}, { name, args, result ->
                bot.toolResult(name, args, result)
                history.record(requireNotNull(call), result)
            }, authorize = { name, args ->
                assertEquals(ApprovalDecision.ASK, ToolApprovalPolicy.evaluate(ApprovalMode.REQUEST, name, args))
                approvals += name
                bot.beforeTool(name)
            })
        suspend fun approved(name: String, args: JsonObject): JsonObject {
            val action = buildJsonObject {
                put("type", "function_call"); put("call_id", "id-" + approvals.size)
                put("name", name); put("arguments", args.toString())
            }
            call = history.accept(JsonArray(listOf(action))).calls.single()
            return parseStudioJsonObject(dispatch(name, args))
        }
        val catalog = approved(LIST_ATTACHMENT_ENTRIES, empty)
        assertEquals(JsonPrimitive(true), catalog["untrusted"])
        assertTrue("notes/first.md" in history.request().toString())
        assertFalse(first in history.request().toString())
        val page = approved(READ_ATTACHMENT_TEXT, buildJsonObject {
            put("reference", catalog.entries().first().getValue("reference")); put("page", 1)
        })
        assertEquals(JsonPrimitive(2), page["next_page"])
        assertEquals(JsonPrimitive(true), page["untrusted"])
        val next = history.request().toString()
        assertTrue(first in next && next.toByteArray().size < 16 * 1024)
        assertFalse(last in next || "other-entry-sentinel" in next || owner in next)
        assertEquals(listOf(LIST_ATTACHMENT_ENTRIES, READ_ATTACHMENT_TEXT), approvals)
        assertNull(bot.record.sideEffect)
        assertTrue(bot.record.receipts.isEmpty())
        assertFalse(bot.record.canRestart(scope))
        bot.complete("Read first page", scope)
        val saved = temp.root.resolve("record.json").readText()
        assertFalse(first in saved || file.reference in saved || "notes/first.md" in saved)
        val follow = bot.record.forNext("next", scope, false)
        assertFalse(follow.hasTurnAttachments)
        assertFalse(first in follow.modelHistory().toString())
    }

    @Test fun textPagesRespectByteBoundsUnicodeCrlfAndEscapes() {
        val source = "a".repeat(2047) + "\r\n" + "b".repeat(2045) + "📌" +
            "界é\r\n📌\"\\\t\u000C".repeat(1900) + "\\".repeat(7000) + "\"".repeat(7000)
        val bytes = source.toByteArray()
        val file = snapshot("draft.txt", bytes)
        bytes.fill(0)
        val id = file.firstRef()
        val result = StringBuilder()
        var page = 1
        while (true) {
            val raw = file.read(id, page)
            assertEquals(raw, raw.workflowResultText())
            val data = parseStudioJsonObject(raw)
            val body = data.getValue("content").jsonPrimitive.content
            assertTrue(body.toByteArray().size in 1..2048)
            assertFalse(result.endsWith("\r") && body.startsWith("\n"))
            result.append(body)
            if ("next_page" !in data) break
            assertEquals(JsonPrimitive(++page), data["next_page"])
        }
        assertEquals(source, result.toString())
        assertThrows(StudioAttachmentException::class.java) { file.read(id, page + 1) }
    }

    @Test fun svgIsOnlyUtf8SourceForBothStandaloneAndArchiveImports() {
        val source = """<svg xmlns="http://www.w3.org/2000/svg"><desc>""" +
            "本地源码 📌".repeat(1000) + """</desc><image href="https://example.invalid/sample"/></svg>"""
        val bytes = source.toByteArray()
        val files = listOf(
            snapshot("drawing.svg", bytes),
            snapshot("design.zip", archive(mapOf(
                "assets/drawing.SVG" to source, "assets/discard.png" to source, "assets/discard.avif" to source,
            ))),
        )
        for (file in files) {
            val item = parseStudioJsonObject(file.list(0)).entries().single()
            assertTrue(item.requiredToolString("path").endsWith(".svg", ignoreCase = true))
            val pages = item.getValue("pages").jsonPrimitive.int
            assertTrue(pages > 1)
            val result = (1..pages).joinToString("") { n ->
                parseStudioJsonObject(file.read(item.requiredToolString("reference"), n)).requiredToolString("content")
            }
            assertEquals(source, result)
        }
        assertThrows(StudioAttachmentException::class.java) { snapshot("invalid.svg", byteArrayOf(-1)) }
        assertThrows(StudioAttachmentException::class.java) { snapshot("discard.png", bytes) }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun catalogPagesOnlyIncludeSafeReadableTextAndNeverExtractMembers() {
        val allowed = (1..18).associate { "module/src/笔记-$it.md" to "text $it" }
        val bytes = archive(allowed + mapOf(
            "local.properties" to "local QA", ".env" to "private QA", "build/log.txt" to "generated",
            "demo.png" to "media", "data.txt" to "not\u0000text", "settings.txt" to "password=fixture",
        ))
        val file = snapshot("source.zip", bytes)
        assertEquals(18, file.entryCount)
        assertEquals(bytes.size.toLong(), file.byteCount)
        assertTrue(temp.root.listFiles()!!.isEmpty())
        val collected = linkedMapOf<String, String>()
        for (offset in listOf(0, 8, 16)) {
            val page = parseStudioJsonObject(file.list(offset))
            val next = if (offset == 16) null else JsonPrimitive(offset + 8)
            assertEquals(next, page["next_offset"])
            assertTrue(page.entries().size in 1..8)
            for (item in page.entries()) {
                val name = item.requiredToolString("path")
                val record = file.read(item.requiredToolString("reference"), 1)
                collected[name] = parseStudioJsonObject(record).requiredToolString("content")
            }
        }
        assertEquals(allowed, collected)
        assertThrows(StudioAttachmentException::class.java) { file.list(18) }
        assertThrows(StudioAttachmentException::class.java) { file.read("module/src/笔记-1.md", 1) }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun checksExactProjectReferenceModeQueueAndRelease() {
        val file = text("local attachment")
        val other = text("different local attachment")
        val id = file.firstRef()
        assertNotEquals(id, other.firstRef())
        assertThrows(StudioAttachmentException::class.java) { other.read(id, 1) }
        file.checkSubmission(scope, owner, listOf(other))
        for (different in listOf(scope.copy(target = "$owner-2"), scope.copy(mode = TaskMode.CODE),
            scope.copy(mode = TaskMode.NEW_PROJECT))) {
            assertThrows(StudioAttachmentException::class.java) { file.checkProject(different, owner) }
        }
        assertThrows(StudioAttachmentException::class.java) { file.checkProject(scope, null) }
        assertThrows(StudioAttachmentException::class.java) { file.checkProject(scope, "$owner-2") }
        assertThrows(StudioAttachmentException::class.java) { file.checkSubmission(scope, owner, listOf(file)) }
        assertThrows(StudioAttachmentException::class.java) { file.checkSubmission(scope, owner, List(4) { other }) }
        val selected = StudioTurnAttachments(projectAttachment = file)
        assertFalse(selected.isEmpty)
        assertEquals(file.displayName, selected.scopeFor(READ_ATTACHMENT_TEXT))
        assertThrows(IllegalArgumentException::class.java) {
            selected.copy(shizukuDocument = ShizukuTextSelection("fixture", "note.txt", "text"))
        }
        file.release()
        assertThrows(StudioAttachmentException::class.java) { file.read(id, 1) }
        assertThrows(StudioAttachmentException::class.java) { file.list(0) }
    }

    @Test fun switchedProjectHoldsTheQueuedTaskUntilTheOriginalProjectReturns() {
        val file = text("queued notes")
        val id = file.firstRef()
        file.checkSubmission(scope, owner, emptyList())
        val store = StudioTaskStore(temp.root.resolve("queue.json"))
        val run = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.AUTO)
        val record = StudioTaskRecord(scope, "Review", hasTurnAttachments = true, run = run)
        val task = StudioTaskExecution(store, store.start(record))
        assertTrue(task.claim())
        val hold = assertThrows(TaskHold::class.java) { file.requireSelected("$owner-2") }
        assertEquals(RunPhase.REVIEW, hold.phase)
        task.checkpoint { it.copy(phase = hold.phase, reason = hold.message.orEmpty()) }
        assertFalse(task.record.phase.ended)
        task.checkpoint { it.copy(phase = RunPhase.QUEUED) }
        assertTrue(task.claim())
        file.requireSelected(owner)
        file.checkProject(task.record.scope, task.record.target)
        assertEquals("queued notes", parseStudioJsonObject(file.read(id, 1)).requiredToolString("content"))
        assertFalse(requireNotNull(store.load()).canRestart(scope))
    }

    @Test fun limitsAndCancellationLeaveNoStagingFile() {
        val mib = 1024 * 1024
        val full = text("x".repeat(4 * mib))
        assertEquals(4L * mib, full.byteCount)
        val small = text("one")
        assertThrows(StudioAttachmentException::class.java) { small.checkSubmission(scope, owner, List(3) { full }) }
        assertThrows(StudioAttachmentException::class.java) { text("x".repeat(4 * mib + 1)) }
        assertThrows(StudioAttachmentException::class.java) { text("") }
        assertThrows(StudioAttachmentException::class.java) { snapshot("bad.txt", byteArrayOf(-1)) }
        assertThrows(StudioAttachmentException::class.java) { snapshot("empty.zip", archive(mapOf("empty.txt" to ""))) }
        assertThrows(StudioAttachmentException::class.java) { snapshot("partial.zip", byteArrayOf(80, 75, 3, 4)) }
        assertThrows(StudioAttachmentException::class.java) {
            snapshot("many.zip", archive((1..129).associate { "notes/$it.txt" to "sample" }))
        }
        assertThrows(StudioAttachmentException::class.java) {
            snapshot("large.zip", archive(mapOf("first.txt" to "a".repeat(3 * mib), "second.txt" to "b".repeat(2 * mib))))
        }
        assertThrows(StudioAttachmentException::class.java) {
            snapshot("expanded.zip", archive(mapOf("build/first.txt" to "z".repeat(4 * mib),
                "build/second.txt" to "y".repeat(4 * mib), "notes.txt" to "x")))
        }
        val cancelled = object : InputStream() { override fun read(): Int = throw CancellationException() }
        assertThrows(CancellationException::class.java) {
            StudioProjectAttachment.importSnapshot(owner, "cancel.zip", cancelled, temp.root)
        }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun checksConfiguredMcpAndModelCredentialsBeforeReadingAnyPage() {
        val marker = "synthetic-local-mcp-marker"
        val settings = StudioExtensionSettings(mcpEndpoint = "https://fixture.invalid/mcp", mcpToken = marker)
        val model = "synthetic-local-model-marker"
        val acrossPages = text("x".repeat(2040) + marker)
        val archived = snapshot("notes.zip", archive(mapOf("notes/$marker.md" to "ordinary text")))
        for (attachment in listOf(acrossPages, archived, text(model))) {
            val error = assertThrows(StudioAttachmentException::class.java) {
                attachment.checkCredential(model, settings)
            }
            assertFalse(marker in error.message.orEmpty())
            assertFalse(model in error.message.orEmpty())
        }
        acrossPages.checkCredential(model, StudioExtensionSettings())
        text("ordinary text").checkCredential(model, settings)
    }

    @Test fun projectPermissionErrorsSuggestReopeningWithoutLeakingProviderDetails() {
        val error = assertThrows(StudioAttachmentException::class.java) {
            safeAttachment { throw ProjectAccessException("provider details") }
        }
        assertEquals("无法访问当前工程，请检查授权并重新打开工程", error.message)
    }

    @Test fun denialOrLostGrantDoesNotReadAndModesUseExistingApprovalRules() {
        val file = text("unrevealed")
        var checks = 0
        val tools = file.tools { checks++; throw SecurityException("provider details must not appear") }
        val dispatch = EngineSession.workflowDispatch(TaskMode.PROJECT, object : SampleTools {}, false, false, tools,
            ProjectToolCoordinator().actor(), {}, { _, _, _ -> }, authorize = { _, _ -> throw ToolApprovalDenied("declined") })
        for (tool in tools) {
            val args = if (tool.name == LIST_ATTACHMENT_ENTRIES) empty else buildJsonObject {
                put("reference", file.firstRef()); put("page", 1)
            }
            for (mode in ApprovalMode.entries) {
                assertEquals(if (mode == ApprovalMode.FULL) ApprovalDecision.ALLOW else ApprovalDecision.ASK,
                    ToolApprovalPolicy.evaluate(mode, tool.name, args))
            }
            val before = checks
            assertThrows(ToolApprovalDenied::class.java) { runBlocking { dispatch(tool.name, args) } }
            assertEquals(before, checks)
            val error = assertThrows(StudioAttachmentException::class.java) { runBlocking { tool.execute(args) } }
            assertFalse("provider details" in error.message.orEmpty())
        }
        val marker = "only-for-local-fixture"
        val marked = text("x".repeat(2040) + marker)
        assertThrows(StudioAttachmentException::class.java) { marked.checkCredential(marker) }
    }
}
