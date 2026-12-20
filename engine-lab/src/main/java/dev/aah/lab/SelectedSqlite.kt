package dev.aah.lab

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.net.Uri
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class SqliteReadException(message: String) : IOException(message)

private val preparedSnapshotDirectories = mutableSetOf<File>()
private val snapshotName = Regex("""selected-sqlite--?\d+\.db""")

private const val MAX_TEXT_BYTES = 120

/** The SQL projection supplies at most one extra byte to signal truncation. */
internal fun sqliteTextCell(bytes: ByteArray, encoding: Charset): JsonElement {
    if (bytes.size <= MAX_TEXT_BYTES) return JsonPrimitive(String(bytes, encoding))
    val decoder = encoding.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    // This is a prefix, not end-of-input: leave an incomplete trailing code point unconsumed.
    val chars = CharBuffer.allocate(MAX_TEXT_BYTES)
    decoder.decode(ByteBuffer.wrap(bytes, 0, MAX_TEXT_BYTES), chars, false)
    chars.flip()
    return buildJsonObject {
        put("text", chars.toString())
        put("truncated", true)
    }
}

// Run once per process before creating any new snapshots, including after a force-stop or upgrade.
internal fun cleanInterruptedSqliteImports(context: Context) {
    val directory = context.cacheDir
    synchronized(preparedSnapshotDirectories) {
        if (directory in preparedSnapshotDirectories) return
        val copies = directory.listFiles { file -> snapshotName.matches(file.name) }
            ?: throw SqliteReadException("无法检查 SQLite 临时目录")
        for (copy in copies) {
            if (!SQLiteDatabase.deleteDatabase(copy) && copy.exists()) {
                throw SqliteReadException("无法清理上次导入的 SQLite 临时副本")
            }
        }
        preparedSnapshotDirectories.add(directory)
    }
}

/** Open one independent SQLite export selected or shared by the user. */
internal class SelectedSqlite(context: Context, uri: Uri) : SampleTools, AutoCloseable {
    private data class Snapshot(val file: File, val database: SQLiteDatabase, val encoding: Charset)
    private data class Names(val items: List<String>, val truncated: Boolean)

    private val snapshot = openSnapshot(context, uri)
    private val database get() = snapshot.database
    private var closed = false
    private var catalog: Names? = null
    private val counts = mutableMapOf<String, Long>()

    @Volatile var hasReadContent = false
        private set

    fun tableNames(): List<String> = verified { listTables().items }

    override fun listDatabaseTables(): String = verified {
        val tables = listTables()
        buildJsonObject {
            put("tables", JsonArray(tables.items.map(::JsonPrimitive)))
            put("truncated", tables.truncated)
        }.toString()
    }

    override fun countDatabaseRows(table: String): String = verified {
        counts.getOrPut(table) {
            val name = ordinaryTable(table)
            database.rawQuery("SELECT count(*) FROM main.$name NOT INDEXED", null).use { rows ->
                check(rows.moveToFirst())
                rows.getLong(0)
            }
        }.toString()
    }

    override fun readDatabaseRows(table: String, offset: Int): String = verified {
        require(offset >= 0) { "SQLite 行偏移量不能为负数" }
        val name = ordinaryTable(table)
        val columns = columns(name)
        if (columns.items.isEmpty()) throw SqliteReadException("此表没有可预览的普通列")

        val projection = columns.items.joinToString { column ->
            val field = "source." + quoteIdentifier(column)
            "typeof($field), CASE typeof($field) " +
                "WHEN 'blob' THEN length($field) " +
                "WHEN 'text' THEN substr(CAST($field AS BLOB), 1, ${MAX_TEXT_BYTES + 1}) " +
                "ELSE $field END"
        }
        val metadata = buildJsonObject {
            put("table", table)
            put("offset", offset)
            put("columns", JsonArray(columns.items.map(::JsonPrimitive)))
            put("columnsTruncated", columns.truncated)
        }
        val items = mutableListOf<JsonArray>()
        var more = false
        var used = metadata.toString().length + RESULT_METADATA_RESERVE
        database.rawQuery(
            "SELECT $projection FROM main.$name AS source NOT INDEXED LIMIT ${MAX_ROWS + 1} OFFSET ?",
            arrayOf(offset.toString()),
        ).use { rows ->
            while (rows.moveToNext()) {
                if (items.size == MAX_ROWS) {
                    more = true
                    break
                }
                val row = JsonArray(columns.items.indices.map { readCell(rows, it * 2) })
                val size = row.toString().length + 1
                if (used + size > MAX_RESULT_CHARS) {
                    more = true
                    break
                }
                items.add(row)
                used += size
            }
        }
        check(!more || items.isNotEmpty()) { "SQLite 行预览超出输出上限" }
        buildJsonObject {
            for ((key, value) in metadata) put(key, value)
            put("rows", JsonArray(items))
            put("nextOffset", if (more) JsonPrimitive(offset.toLong() + items.size) else JsonNull)
        }.toString()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            database.close()
        } finally {
            SQLiteDatabase.deleteDatabase(snapshot.file)
        }
    }

    private fun listTables(): Names {
        catalog?.let { return it }
        val names = mutableListOf<String>()
        var truncated = false
        var used = RESULT_METADATA_RESERVE
        database.rawQuery(
            "SELECT substr(entry.name, 1, ${MAX_TABLE_NAME + 1}) FROM main.sqlite_master AS entry " +
                "WHERE $ORDINARY_TABLE LIMIT ${MAX_TABLES + 1}",
            null,
        ).use { rows ->
            while (rows.moveToNext()) {
                val name = rows.getString(0)
                if (!validIdentifier(name, MAX_TABLE_NAME)) {
                    truncated = true
                    continue
                }
                val size = JsonPrimitive(name).toString().length + 1
                if (names.size == MAX_TABLES || used + size > MAX_RESULT_CHARS) {
                    truncated = true
                    break
                }
                names.add(name)
                used += size
            }
            // The SQL limit may also have been reached if some names were unusable.
            if (rows.count > MAX_TABLES) truncated = true
        }
        return Names(names.sorted(), truncated).also { catalog = it }
    }

    private fun ordinaryTable(table: String): String {
        require(validIdentifier(table, MAX_TABLE_NAME)) { "SQLite 表名无效或超出长度限制" }
        val exists = database.rawQuery(
            "SELECT 1 FROM main.sqlite_master AS entry WHERE entry.name = ? COLLATE BINARY " +
                "AND $ORDINARY_TABLE LIMIT 1",
            arrayOf(table),
        ).use { it.moveToFirst() }
        if (!exists) throw SqliteReadException("所选 SQLite 文件中没有该普通表")
        return quoteIdentifier(table)
    }

    private fun columns(quotedTable: String): Names {
        val names = mutableListOf<String>()
        var truncated = false
        // Unlike table_list, this only inspects the verified table. table_info omits generated columns.
        database.rawQuery("PRAGMA main.table_info($quotedTable)", null).use { rows ->
            while (rows.moveToNext()) {
                val name = rows.getString(1)
                if (!validIdentifier(name, MAX_COLUMN_NAME)) {
                    truncated = true
                    continue
                }
                if (names.size == MAX_COLUMNS) {
                    truncated = true
                    break
                }
                names.add(name)
            }
        }
        return Names(names, truncated)
    }

    private fun readCell(rows: Cursor, type: Int): JsonElement {
        val value = type + 1
        return when (rows.getString(type)) {
            "integer" -> JsonPrimitive(rows.getLong(value))
            "real" -> {
                val number = rows.getDouble(value)
                if (number.isFinite()) JsonPrimitive(number) else JsonPrimitive(number.toString())
            }
            "blob" -> buildJsonObject { put("blobBytes", rows.getLong(value)) }
            "text" -> sqliteTextCell(rows.getBlob(value), snapshot.encoding)
            else -> JsonNull
        }
    }

    private inline fun <T> verified(read: () -> T): T = synchronized(this) {
        check(!closed) { "SQLite 文件已关闭" }
        ensureNotInterrupted()
        val result = try {
            read()
        } catch (_: SQLiteException) {
            throw SqliteReadException("无法读取 SQLite 内容。请检查文件是否损坏，或重新导出。")
        }
        ensureNotInterrupted()
        hasReadContent = true
        result
    }

    private companion object {
        const val MAX_FILE_BYTES = 64L * 1024 * 1024
        const val MAX_TABLES = 64
        const val MAX_TABLE_NAME = 160
        const val MAX_COLUMNS = 12
        const val MAX_COLUMN_NAME = 64
        const val MAX_ROWS = 20
        const val MAX_RESULT_CHARS = 15_000
        const val RESULT_METADATA_RESERVE = 128
        val sqliteMagic = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

        // sqlite_master also labels virtual tables 'table', but they do not own a root page.
        // For built-in virtual modules, omit their backing tables without initializing the module.
        val ORDINARY_TABLE = """
            entry.type = 'table' AND entry.rootpage > 0
            AND entry.name = entry.tbl_name COLLATE BINARY
            AND substr(entry.name, 1, 7) <> 'sqlite_' COLLATE NOCASE
            AND substr(entry.sql, 1, 13) = 'CREATE TABLE '
            AND NOT EXISTS (
                SELECT 1 FROM main.sqlite_master AS virtual
                WHERE virtual.type = 'table' AND virtual.rootpage = 0
                AND substr(virtual.sql, 1, 21) = 'CREATE VIRTUAL TABLE '
                AND substr(entry.name, 1, length(virtual.name) + 1) = virtual.name || '_' COLLATE NOCASE
                AND substr(entry.name, length(virtual.name) + 2) COLLATE NOCASE IN (
                    'content', 'segments', 'segdir', 'docsize', 'stat', 'data', 'idx', 'config', 'node', 'rowid', 'parent'
                )
            )
        """.trimIndent()

        private fun quoteIdentifier(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

        private fun validIdentifier(name: String, limit: Int) = name.length in 1..limit && '\u0000' !in name

        private fun openSnapshot(context: Context, uri: Uri): Snapshot {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "请从系统文件选择器或其他应用共享 SQLite 文件" }
            cleanInterruptedSqliteImports(context)
            val file = try {
                File.createTempFile("selected-sqlite-", ".db", context.cacheDir)
            } catch (_: IOException) {
                throw SqliteReadException("无法创建 SQLite 临时副本，请检查设备存储空间")
            }
            var database: SQLiteDatabase? = null
            try {
                copyExport(context.contentResolver, uri, file)
                ensureNotInterrupted()
                val opened = SQLiteDatabase.openDatabase(
                    file.absolutePath, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                ) { /* This private copy is cleaned up by the importer. */ }
                database = opened
                opened.execSQL("PRAGMA trusted_schema=OFF")
                opened.execSQL("PRAGMA query_only=ON")
                opened.execSQL("PRAGMA cell_size_check=ON")
                opened.rawQuery("SELECT 1 FROM main.sqlite_master LIMIT 1", null).use { it.moveToFirst() }
                val encoding = opened.rawQuery("PRAGMA main.encoding", null).use {
                    check(it.moveToFirst())
                    when (it.getString(0)) {
                        "UTF-8" -> Charsets.UTF_8
                        "UTF-16le" -> Charsets.UTF_16LE
                        "UTF-16be" -> Charsets.UTF_16BE
                        else -> throw SqliteReadException("此 SQLite 文件使用了不支持的文本编码")
                    }
                }
                return Snapshot(file, opened, encoding)
            } catch (error: Throwable) {
                try {
                    database?.close()
                } finally {
                    SQLiteDatabase.deleteDatabase(file)
                }
                throw when (error) {
                    is SqliteReadException -> error
                    is SecurityException -> SqliteReadException("SQLite 文件的读取授权已失效，请重新选择")
                    is SQLiteException, is IOException -> SqliteReadException("无法打开 SQLite 文件。请检查文件或重新导出。")
                    else -> error
                }
            }
        }

        private fun copyExport(resolver: ContentResolver, uri: Uri, file: File) {
            val asset = resolver.openAssetFileDescriptor(uri, "r")
                ?: throw SqliteReadException("无法打开所选 SQLite 文件")
            asset.use {
                val declaredLength = it.length
                checkSize(declaredLength)
                DataInputStream(it.createInputStream().buffered()).use { input ->
                    val header = ByteArray(100)
                    try {
                        input.readFully(header)
                    } catch (_: EOFException) {
                        throw SqliteReadException("所选文件不是完整的 SQLite 数据库")
                    }
                    val pageSize = validateHeader(header)
                    var copied = header.size.toLong()
                    file.outputStream().buffered().use { output ->
                        output.write(header)
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            ensureNotInterrupted()
                            val count = input.read(buffer)
                            if (count == -1) break
                            copied += count
                            checkSize(copied)
                            output.write(buffer, 0, count)
                        }
                    }
                    val fields = ByteBuffer.wrap(header)
                    val pages = Integer.toUnsignedLong(fields.getInt(28))
                    val reliablePageCount = pages > 0 && fields.getInt(24) == fields.getInt(92)
                    if (copied < pageSize || copied % pageSize != 0L ||
                        declaredLength >= 0 && copied != declaredLength ||
                        reliablePageCount && copied != pages * pageSize
                    ) {
                        throw SqliteReadException("SQLite 文件不完整或导出期间发生变化，请重新导出单文件")
                    }
                }
            }
        }

        private fun validateHeader(header: ByteArray): Int {
            if (!header.copyOf(sqliteMagic.size).contentEquals(sqliteMagic)) {
                throw SqliteReadException("所选文件不是 SQLite 数据库")
            }
            if (header[18] == 2.toByte() || header[19] == 2.toByte()) {
                throw SqliteReadException("所选文件采用 WAL 格式，请从来源应用重新导出独立的 SQLite 单文件")
            }
            val encodedPageSize = ByteBuffer.wrap(header).getShort(16).toInt() and 0xffff
            val pageSize = if (encodedPageSize == 1) 65536 else encodedPageSize
            if (header[18] != 1.toByte() || header[19] != 1.toByte() ||
                pageSize !in 512..65536 || pageSize and (pageSize - 1) != 0
            ) {
                throw SqliteReadException("SQLite 文件头无效，请重新导出")
            }
            return pageSize
        }

        private fun checkSize(size: Long) {
            if (size > MAX_FILE_BYTES) throw SqliteReadException("SQLite 文件超过 64 MiB 导入上限")
        }

        private fun ensureNotInterrupted() {
            if (Thread.currentThread().isInterrupted) throw CancellationException("SQLite 读取已取消")
        }
    }
}
