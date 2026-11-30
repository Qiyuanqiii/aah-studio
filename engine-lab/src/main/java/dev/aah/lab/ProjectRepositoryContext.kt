package dev.aah.lab

import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PushbackReader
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

internal data class ProjectTextPosition(val line: Int = 1, val column: Int = 1)
internal data class ProjectTextPage(val content: String, val next: ProjectTextPosition? = null)
internal data class ProjectEditorDocument(val page: ProjectTextPage, val editable: Boolean = false)
internal class ProjectTextFormatException : IOException()

/** Streams UTF-8 text while retaining the line and UTF-16 column of the next character. */
internal class ProjectTextReader(input: InputStream) : AutoCloseable {
    private val reader = PushbackReader(InputStreamReader(input, Charsets.UTF_8.newDecoder()).buffered(), 1)
    private var line = 1
    private var column = 1
    val position get() = ProjectTextPosition(line, column)

    private fun peek(): Int = reader.read().also { if (it != -1) reader.unread(it) }
    fun hasMore(): Boolean = peek() != -1

    fun seek(position: ProjectTextPosition) {
        require(position.line >= 1 && position.column >= 1) { "行号和列号从 1 开始" }
        while ((line < position.line || line == position.line && column < position.column) && hasMore()) {
            checkCancellation()
            readUnit()
        }
    }

    fun readChunk(limit: Int): String = buildString {
        checkCancellation()
        val startLine = line
        while (line == startLine && length < limit && hasMore()) readUnit(this)
    }

    fun readPage(first: ProjectTextPosition, maxChars: Int, maxLines: Int): ProjectTextPage {
        seek(first)
        require(position == first || !hasMore()) { "指定列超出此行的字符边界" }
        val startLine = line
        val text = buildString {
            while (length < maxChars && line - startLine < maxLines && hasMore()) {
                append(readChunk(maxChars - length))
            }
        }
        return ProjectTextPage(text, position.takeIf { hasMore() })
    }

    private fun readUnit(output: StringBuilder? = null) {
        val char = reader.read().toChar()
        if (char.isISOControl() && char !in "\t\r\n\u000C") throw ProjectTextFormatException()
        output?.append(char)
        when {
            char == '\n' || char == '\r' -> {
                if (char == '\r' && peek() == '\n'.code) {
                    reader.read()
                    output?.append('\n')
                }
                line++
                column = 1
            }
            char.isHighSurrogate() -> {
                val low = reader.read().toChar()
                if (!low.isLowSurrogate()) throw ProjectTextFormatException()
                output?.append(low)
                column += 2
            }
            else -> column++
        }
    }

    override fun close() = reader.close()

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

internal data class ProjectTextMatch(val path: String, val line: Int, val preview: String)
internal data class ProjectSearchPage(val matches: List<ProjectTextMatch>, val next: ProjectSearchCursor?)

internal class ProjectTextSearch(private val query: String) {
    val matches = mutableListOf<ProjectTextMatch>()
    private var charsLeft = 1_000_000
    private var resultLength = 0
    val full: Boolean get() = charsLeft <= 0 || matches.size >= 24 || resultLength >= 8_000

    fun scan(path: String, reader: ProjectTextReader, cursor: ProjectSearchCursor?): ProjectSearchCursor? {
        val matchCount = matches.size
        val previousLength = resultLength
        try {
            reader.seek(cursor?.position ?: ProjectTextPosition())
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
                        val from = window.characterBoundary(maxOf(0, match - 80))
                        val to = window.characterBoundary(minOf(window.length, match + query.length + 80))
                        val preview = window.substring(from, to)
                        matches += ProjectTextMatch(path, start.line, preview)
                        resultLength += path.length + preview.length + 16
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
        } catch (_: CharacterCodingException) {
            matches.subList(matchCount, matches.size).clear()
            resultLength = previousLength
            return null
        } catch (_: ProjectTextFormatException) {
            matches.subList(matchCount, matches.size).clear()
            resultLength = previousLength
            return null
        }
    }

    private fun String.characterBoundary(index: Int): Int =
        if (index > 0 && getOrNull(index)?.isLowSurrogate() == true) index - 1 else index
}
