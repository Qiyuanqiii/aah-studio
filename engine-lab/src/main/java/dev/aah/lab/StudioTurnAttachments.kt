package dev.aah.lab

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive

internal data class StudioTurnAttachments(
    val document: Uri? = null,
    val documentName: String = "",
    val shizukuDocument: ShizukuTextSelection? = null,
    val database: Uri? = null,
    val databaseName: String = "",
    val projectAttachment: StudioProjectAttachment? = null,
) {
    init { require(projectAttachment == null || !hasDocument) { "工程附件和原文本不能同时选择" } }

    val hasDocument get() = document != null || shizukuDocument != null
    val isEmpty get() = !hasDocument && database == null && projectAttachment == null

    fun scopeFor(tool: String): String? = when (tool) {
        LIST_ATTACHMENT_ENTRIES, READ_ATTACHMENT_TEXT -> projectAttachment?.displayName
        "read_document", "find_document_text" -> documentName.takeIf { hasDocument }
        "list_database_tables", "count_database_rows", "read_database_rows" -> databaseName.takeIf { database != null }
        else -> null
    }
}

internal class StudioAttachmentTools(
    private val context: Context,
    private val attachments: StudioTurnAttachments,
    private val log: (String) -> Unit,
    private val currentProject: () -> Uri? = { null },
) : AutoCloseable {
    private val document by lazy {
        attachments.shizukuDocument?.let { SelectedDocument.fromText(it.text, log) }
            ?: SelectedDocument(context.contentResolver, requireNotNull(attachments.document), log)
    }
    private var database: SelectedSqlite? = null

    fun tools(): List<AgentExtensionTool> = buildList {
        attachments.projectAttachment?.let { file ->
            addAll(file.tools {
                val project = currentProject()
                file.requireSelected(project?.toString())
                try {
                    AndroidProjectTree(context, requireNotNull(project)).checkAccess()
                } catch (_: ProjectAccessException) {
                    throw TaskHold(RunPhase.REVIEW, "请恢复原工程的读取授权后继续")
                }
                file.requireSelected(currentProject()?.toString())
            })
        }
        if (attachments.hasDocument) {
            add(extensionTool("read_document", "Read a page from the attached text file. Use page -1 for its end.",
                mapOf("page" to extensionType("integer"))) { args ->
                runInterruptible { document.readDocument(args.getValue("page").jsonPrimitive.int) }
            })
            add(extensionTool("find_document_text", "Search the attached text file for a word or identifier.",
                mapOf("query" to extensionType("string"))) { args ->
                runInterruptible { document.findDocumentText(args.getValue("query").jsonPrimitive.content) }
            })
        }
        if (attachments.database != null) {
            add(extensionTool("list_database_tables", "List ordinary tables in the attached SQLite export.") {
                runInterruptible { openDatabase().listDatabaseTables() }
            })
            add(extensionTool("count_database_rows", "Count records in one listed table in the attached SQLite export.",
                mapOf("table" to extensionType("string"))) { args ->
                runInterruptible { openDatabase().countDatabaseRows(args.getValue("table").jsonPrimitive.content) }
            })
            add(extensionTool("read_database_rows", "Read a bounded page from one listed table in the attached SQLite export.",
                mapOf("table" to extensionType("string"), "offset" to extensionType("integer"))) { args ->
                runInterruptible {
                    val offset = args.getValue("offset").jsonPrimitive.int
                    require(offset >= 0) { "SQLite 行偏移量不能为负数" }
                    openDatabase().readDatabaseRows(args.getValue("table").jsonPrimitive.content, offset)
                }
            })
        }
    }

    private fun openDatabase() = database
        ?: SelectedSqlite(context, requireNotNull(attachments.database)).also { database = it }

    override fun close() { database?.close() }
}
