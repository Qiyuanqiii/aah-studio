package dev.aah.lab

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.concurrent.CancellationException

internal object ProjectRepositoryContext {
    private val excludedDirectories = setOf(
        ".git", ".hg", ".svn", ".gradle", ".kotlin", ".idea", ".cache", ".venv",
        ".next", ".nuxt", "build", "out", "dist", "target", "generated", "node_modules", "__pycache__",
        ".ssh", ".aws", ".gnupg", ".kube", ".docker", ".credentials", ".secrets", "credentials", "secrets", "keystores",
    )
    private val excludedFiles = setOf(
        ".git", ".git-credentials", ".netrc", "_netrc", ".npmrc", ".pypirc", ".dockercfg", ".htpasswd",
        "local.properties", "secrets.properties", "keystore.properties", "signing.properties", "credentials.properties",
        "credentials.json", "credentials.yaml", "credentials.yml", "secrets.json", "secrets.yaml", "secrets.yml",
        "service-account.json", "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa",
    )
    private val credentialExtensions = setOf("jks", "keystore", "p12", "pfx", "pem", "key", "ppk")
    private val binaryExtensions = setOf("jar", "aar", "apk", "aab", "dex", "class", "so", "dll", "exe", "zip", "gz", "pdf")

    fun allowsDirectory(path: String): Boolean = path.isEmpty() || path.split('/').all(::allowsName)

    fun allowsFile(path: String): Boolean =
        path.isNotEmpty() && allowsDirectory(path) && path.substringAfterLast('.', "").lowercase() !in binaryExtensions

    private fun allowsName(part: String): Boolean {
        val name = part.lowercase()
        return name.isNotEmpty() && name != "." && name != ".." &&
            name.none { it == '\\' || it == ':' || it.isISOControl() } &&
            name !in excludedDirectories && name !in excludedFiles &&
            name != ".env" && !name.startsWith(".env.") && name != ".envrc" &&
            name.substringAfterLast('.', "") !in credentialExtensions
    }
}

internal fun projectFilenameGlob(glob: String): (String) -> Boolean {
    if (glob.isEmpty()) return { true }
    require(glob.length <= 255 && glob != "." && glob != ".." &&
        glob.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }) {
        "文件名通配符仅匹配文件名，请用 directory 指定目录"
    }
    val pattern = Pattern.compile(buildString {
        for (char in glob) {
            when (char) {
                '*' -> append(".*")
                '?' -> append('.')
                else -> {
                    if (char in ".+^$|(){}[]") append('\\')
                    append(char)
                }
            }
        }
    })
    return { path -> pattern.matcher(path.substringAfterLast('/')).matches() }
}

internal data class ProjectTextPosition(val line: Int = 1, val column: Int = 1)
internal data class ProjectTextPage(val content: String, val next: ProjectTextPosition? = null)
internal data class ProjectEditorDocument(val page: ProjectTextPage, val editable: Boolean = false)
internal class ProjectTextFormatException : IOException()

/** Streams UTF-8 text while retaining the line and UTF-16 column of the next character. */
internal class ProjectTextReader(input: InputStream) : AutoCloseable {
    private val reader = InputStreamReader(input, Charsets.UTF_8.newDecoder())
    private val buffer = CharArray(DEFAULT_BUFFER_SIZE)
    private var offset = 0
    private var limit = 0
    private var line = 1
    private var column = 1
    val position get() = ProjectTextPosition(line, column)

    // Look ahead in the decoded block instead of pushing every UTF-16 unit back into the reader.
    fun hasMore(): Boolean {
        if (offset == limit) {
            limit = reader.read(buffer).coerceAtLeast(0)
            offset = 0
        }
        return offset < limit
    }

    fun seek(position: ProjectTextPosition) {
        require(position.line >= 1 && position.column >= 1) { "行号和列号从 1 开始" }
        while ((line < position.line || line == position.line && column < position.column) && hasMore()) {
            checkCancellation()
            readUnit()
        }
    }

    fun readChunk(limit: Int): String = buildString { appendChunk(limit) }

    private fun StringBuilder.appendChunk(maxLength: Int) {
        checkCancellation()
        val startLine = line
        while (line == startLine && length < maxLength && hasMore()) readUnit(this)
    }

    fun readPage(first: ProjectTextPosition, maxChars: Int, maxLines: Int): ProjectTextPage {
        seek(first)
        require(position == first || !hasMore()) { "指定列超出此行的字符边界" }
        val startLine = line
        val text = buildString {
            while (length < maxChars && line - startLine < maxLines && hasMore()) {
                appendChunk(maxChars)
            }
        }
        return ProjectTextPage(text, position.takeIf { hasMore() })
    }

    private fun readUnit(output: StringBuilder? = null) {
        val char = buffer[offset++]
        if (char.isISOControl() && char !in "\t\r\n\u000C") throw ProjectTextFormatException()
        output?.append(char)
        when {
            char == '\n' || char == '\r' -> {
                if (char == '\r' && hasMore() && buffer[offset] == '\n') {
                    offset++
                    output?.append('\n')
                }
                line++
                column = 1
            }
            char.isHighSurrogate() -> {
                if (!hasMore() || !buffer[offset].isLowSurrogate()) throw ProjectTextFormatException()
                output?.append(buffer[offset])
                offset++
                column += 2
            }
            else -> column++
        }
    }

    override fun close() {
        offset = limit
        reader.close()
    }

    private fun checkCancellation() {
        if (Thread.currentThread().isInterrupted) throw CancellationException("项目操作已取消")
    }
}

internal data class ProjectSearchCursor(
    val path: String,
    val position: ProjectTextPosition,
    val matchedLine: Boolean = false,
) {
    fun encode(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString("${position.line}\n${position.column}\n${if (matchedLine) 1 else 0}\n$path".toByteArray())

    companion object {
        fun decode(token: String): ProjectSearchCursor {
            require(token.length <= 6000) { "搜索续页标记无效" }
            val parts = try {
                Base64.getUrlDecoder().decode(token).toString(Charsets.UTF_8).split('\n', limit = 4)
            } catch (error: IllegalArgumentException) {
                throw IllegalArgumentException("搜索续页标记无效", error)
            }
            require(parts.size == 4 && parts[2] in setOf("0", "1") && parts[3].isNotEmpty()) { "搜索续页标记无效" }
            val line = parts[0].toIntOrNull()?.takeIf { it >= 1 }
            val column = parts[1].toIntOrNull()?.takeIf { it >= 1 }
            require(line != null && column != null) { "搜索续页标记无效" }
            return ProjectSearchCursor(parts[3], ProjectTextPosition(line, column), parts[2] == "1")
        }
    }
}

internal data class ProjectTextMatch(val path: String, val line: Int, val preview: String, val column: Int = 1,
    val skippedBefore: Int = 0,
) {
    val columnHint = if (column > 80) " [first_column=$column]" else ""
}
internal data class ProjectSearchPage(
    val matches: List<ProjectTextMatch>,
    val next: ProjectSearchCursor?,
    val skippedLongLines: Int = 0,
)

internal class ProjectTextSearch(private val query: String, regex: Boolean = false) {
    init {
        require(query.length in 1..256 && '\n' !in query && '\r' !in query) { "请输入 1 至 256 个字符的单行搜索词" }
    }

    private val pattern = if (regex) compilePattern(query) else null
    val matches = mutableListOf<ProjectTextMatch>()
    var skippedLongLines = 0
        private set
    private var charsLeft = 1_000_000
    private var resultLength = 0
    private var regexWorkLeft = 8_000_000
    val full: Boolean get() = charsLeft <= 0 || matches.size >= 24 || resultLength >= 8_000 || regexWorkLeft <= 0

    fun scan(path: String, reader: ProjectTextReader, cursor: ProjectSearchCursor?): ProjectSearchCursor? {
        val matchCount = matches.size
        val previousLength = resultLength
        val previousSkipped = skippedLongLines
        try {
            reader.seek(cursor?.position ?: ProjectTextPosition())
            return if (pattern == null) scanLiteral(path, reader, cursor) else scanRegex(path, reader, pattern)
        } catch (_: CharacterCodingException) {
            // Clear this file's matches below.
        } catch (_: ProjectTextFormatException) {
            // Clear this file's matches below.
        }
        matches.subList(matchCount, matches.size).clear()
        resultLength = previousLength
        skippedLongLines = previousSkipped
        return null
    }

    private fun scanLiteral(path: String, reader: ProjectTextReader, cursor: ProjectSearchCursor?): ProjectSearchCursor? {
        var tail = ""
        var matchedLine = cursor?.matchedLine == true && cursor.position.line == reader.position.line
        while (!full && reader.hasMore()) {
            val start = reader.position
            val chunk = reader.readChunk(minOf(charsLeft, 4096))
            charsLeft -= chunk.length
            if (!matchedLine) {
                val window = tail + chunk.trimEnd('\r', '\n')
                val match = window.indexOf(query, (tail.length - query.length + 1).coerceAtLeast(0))
                if (match >= 0) {
                    addMatch(path, start.line, window, match, match + query.length, start.column - tail.length)
                    matchedLine = true
                }
                tail = window.substring(window.characterBoundary(maxOf(0, window.length - query.length - 80)))
            }
            if (reader.position.line != start.line) {
                tail = ""
                matchedLine = false
            }
        }
        if (!reader.hasMore()) return null
        val next = reader.position
        // Preserve a match whose first characters fall on this page and whose last characters follow it.
        val resume = if (matchedLine) next else next.copy(column = maxOf(1, next.column - query.length))
        return ProjectSearchCursor(path, resume, matchedLine)
    }

    private fun scanRegex(path: String, reader: ProjectTextReader, pattern: Pattern): ProjectSearchCursor? {
        while (!full && reader.hasMore()) {
            val start = reader.position
            val lineStart = start.column == 1
            val chunk = reader.readChunk(if (lineStart) MAX_REGEX_LINE_CHARS + 1 else minOf(charsLeft, 4096))
            charsLeft -= chunk.length
            if (!lineStart) continue // Finish an overlong line without matching an incomplete suffix.
            val line = chunk.trimEnd('\r', '\n')
            if (line.length > MAX_REGEX_LINE_CHARS) {
                skippedLongLines++
                continue
            }
            regexWorkLeft -= (line.length + 1) * pattern.programSize()
            val match = pattern.matcher(line)
            if (match.find()) {
                addMatch(path, start.line, line, match.start(), minOf(match.end(), match.start() + 160))
            }
        }
        return if (reader.hasMore()) ProjectSearchCursor(path, reader.position) else null
    }

    private fun addMatch(path: String, line: Int, text: String, start: Int, end: Int, firstColumn: Int = 1) {
        val from = text.characterBoundary(maxOf(0, start - 80))
        val to = text.characterBoundary(minOf(text.length, end + 80))
        val preview = text.substring(from, to)
        val match = ProjectTextMatch(path, line, preview, firstColumn + start, skippedLongLines)
        matches += match
        resultLength += path.length + preview.length + match.columnHint.length + 16
    }

    private fun String.characterBoundary(index: Int): Int =
        if (index > 0 && getOrNull(index)?.isLowSurrogate() == true) index - 1 else index

    private companion object {
        const val MAX_REGEX_LINE_CHARS = 16_384

        fun compilePattern(query: String): Pattern {
            val pattern = try {
                Pattern.compile(query)
            } catch (error: PatternSyntaxException) {
                throw IllegalArgumentException("正则表达式无效：${error.message.orEmpty()}", error)
            }
            require(pattern.programSize() <= 2048) { "正则表达式过于复杂，请简化表达式" }
            return pattern
        }
    }
}
