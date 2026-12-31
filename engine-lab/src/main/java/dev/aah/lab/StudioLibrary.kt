package dev.aah.lab

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.FileVisitResult
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.StandardCopyOption.*
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

internal data class StudioVersion(
    val id: String,
    val project: String,
    val name: String,
    val change: String,
    val session: String,
    val date: Long,
    val previous: String,
    val summary: String,
    val files: Map<String, String>,
    val sizes: Map<String, String>,
    val source: Map<String, String>,
    val omitted: String,
    val packageName: String,
    val certificate: String,
    val tests: String,
    val buildFile: String,
    val evidence: Map<String, String> = emptyMap(),
    val archiveOrder: Long? = null,
) {

    val size get() = sizes.values.sumOf { it.toLong() }
    val restorable get() = source.isNotEmpty() && omitted.isEmpty()
    val apkPath get() = files.keys.firstOrNull { packageName.isNotBlank() && it.endsWith(".apk") }
    val fingerprint get() = sourceFingerprint(source)
    fun difference(other: StudioVersion): List<String> = compareVersionSources(this, other).changes.map { (path, change) ->
        when (change) {
            StudioSourceChange.ADDED -> "+  $path"
            StudioSourceChange.DELETED -> "−  $path"
            StudioSourceChange.MODIFIED -> "修改  $path"
            StudioSourceChange.CURRENT_UNAVAILABLE -> "本版未归档  $path"
            StudioSourceChange.OTHER_UNAVAILABLE -> "对比版未归档  $path"
        }
    }

    fun json() = buildJsonObject {
        put("id", id)
        put("project", project)
        put("name", name)
        put("change", change)
        put("session", session)
        put("date", date)
        archiveOrder?.let { put("archiveOrder", it) }
        put("previous", previous)
        put("summary", summary)
        put("files", JsonObject(files.mapValues { JsonPrimitive(it.value) }))
        put("sizes", JsonObject(sizes.mapValues { JsonPrimitive(it.value) }))
        put("source", JsonObject(source.mapValues { JsonPrimitive(it.value) }))
        put("omitted", omitted)
        put("packageName", packageName)
        put("certificate", certificate)
        put("tests", tests)
        put("buildFile", buildFile)
        put("evidence", JsonObject(evidence.mapValues { JsonPrimitive(it.value) }))
    }

    companion object {
        fun read(value: JsonObject) = StudioVersion(
            id = value.getValue("id").jsonPrimitive.content,
            project = value.getValue("project").jsonPrimitive.content,
            name = value.getValue("name").jsonPrimitive.content,
            change = value.getValue("change").jsonPrimitive.content,
            session = value.getValue("session").jsonPrimitive.content,
            date = value.getValue("date").jsonPrimitive.long,
            archiveOrder = value["archiveOrder"]?.jsonPrimitive?.long,
            previous = value.getValue("previous").jsonPrimitive.content,
            summary = value.getValue("summary").jsonPrimitive.content,
            files = value.getValue("files").jsonObject.mapValues { it.value.jsonPrimitive.content },
            sizes = value.getValue("sizes").jsonObject.mapValues { it.value.jsonPrimitive.content },
            source = value.getValue("source").jsonObject.mapValues { it.value.jsonPrimitive.content },
            omitted = value.getValue("omitted").jsonPrimitive.content,
            packageName = value.getValue("packageName").jsonPrimitive.content,
            certificate = value.getValue("certificate").jsonPrimitive.content,
            tests = value.getValue("tests").jsonPrimitive.content,
            buildFile = value.getValue("buildFile").jsonPrimitive.content,
            evidence = value.getValue("evidence").jsonObject.mapValues { it.value.jsonPrimitive.content },
        )
    }
}

internal fun sourceFingerprint(source: Map<String, String>) = studioDigest(
    source.toSortedMap().entries.joinToString("\n") { "${it.key} ${it.value}" })

private const val HASH_BUFFER_BYTES = 64 * 1024
private const val SOURCE_FILE_BYTES = 1024L * 1024

internal fun InputStream.studioHash(): String = studioHash(ByteArray(HASH_BUFFER_BYTES))

private fun InputStream.studioHash(buffer: ByteArray): String = use {
    val digest = MessageDigest.getInstance("SHA-256")
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
    }
    digest.digest().toHexString()
}

// The file or ZIP entry size is only a hint: reject both truncation and trailing bytes.
private fun InputStream.readSourceBytes(length: Long): ByteArray? {
    require(length in 0..SOURCE_FILE_BYTES)
    val bytes = ByteArray(length.toInt())
    var at = 0
    while (at < bytes.size) {
        val count = read(bytes, at, bytes.size - at)
        if (count <= 0) return null
        at += count
    }
    return bytes.takeIf { read() == -1 }
}

private val sensitive = Regex("""(?i)(-----BEGIN [A-Z ]*PRIVATE KEY|bearer\s+\S+|sk-[a-z0-9_-]{12,}|(?:api[_-]?key|password|secret|token)\s*[:=]\s*["']?[\w\-./+]{6,})""")
internal fun archiveTextSafe(text: String, credentials: List<String>) =
    '\u0000' !in text && !sensitive.containsMatchIn(text) && credentials.none { it.isNotEmpty() && it in text }

internal class SourceInput(val text: Map<String, String>, val omitted: List<String> = emptyList()) {
    val stamps by lazy { text.mapValues { studioDigest(it.value) } }
    val fingerprint get() = sourceFingerprint(stamps)

    companion object {
        fun read(root: File, credentials: List<String>): SourceInput {
            val files = linkedMapOf<String, String>()
            val omitted = mutableListOf<String>()
            var size = 0L
            fun add(path: String, length: Long, open: () -> InputStream) {
                if (!ProjectRepositoryContext.allowsFile(path) || length !in 0..SOURCE_FILE_BYTES || size + length > 12L * 1024 * 1024) {
                    omitted += path
                    return
                }
                val bytes = open().use { it.readSourceBytes(length) } ?: run {
                    omitted += path
                    return
                }
                val text = bytes.toString(Charsets.UTF_8)
                if (!text.toByteArray().contentEquals(bytes) || !archiveTextSafe(text, credentials))
                    omitted += path
                else {
                    files[path] = text
                    size += length
                }
            }
            if (root.isDirectory) root.walkTopDown().filter(File::isFile).forEach {
                add(it.relativeTo(root).invariantSeparatorsPath, it.length(), it::inputStream)
            } else ZipFile(root).use { zip ->
                for (entry in zip.entries()) if (!entry.isDirectory) add(entry.name, entry.size) { zip.getInputStream(entry) }
            }
            return SourceInput(files, omitted)
        }
    }
}

/** A partial scan can only drive read-only browsing, never version decisions or writes. */
internal data class LibraryBrowseResult(val versions: List<StudioVersion>, val unreadable: Int) {
    val complete get() = unreadable == 0
}

/** Private version directory is the commit unit. Readers never enumerate staging directories. */
internal class StudioLibrary(private val root: File) {
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    // All writers take lock. Publish only after the new index/directory becomes visible to list().
    private fun changed() { changes.value++ }

    private fun folder(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return root.resolve(id)
    }
    fun list(): List<StudioVersion> = scan(allowPartial = false).versions
    fun browse(): LibraryBrowseResult = scan(allowPartial = true)

    private fun scan(allowPartial: Boolean): LibraryBrowseResult = synchronized(lock) {
        if (Files.notExists(root.toPath())) return@synchronized LibraryBrowseResult(emptyList(), 0)
        val dirs = checkNotNull(root.listFiles()) { "无法读取作品库" }
        var unreadable = 0
        val versions = dirs.filter { it.isDirectory && !it.name.startsWith('.') }.mapNotNull { dir ->
            try {
                val version = StudioVersion.read(Json.parseToJsonElement(dir.resolve("version.json").readText()).jsonObject)
                check(folder(version.id) == dir)
                check(version.sizes.values.all { (it.toLongOrNull() ?: -1L) >= 0L } &&
                    version.files.keys.all { "files/$it" in version.sizes }) { "归档大小信息不完整" }
                version
            } catch (failure: Exception) {
                // Narrow recovery to reading/decoding this manifest; propagate cancellation
                // and unexpected failures. Directory enumeration itself is never partial.
                if (!allowPartial || failure is java.util.concurrent.CancellationException ||
                    failure is java.io.InterruptedIOException || !(failure is java.io.IOException ||
                    failure is IllegalArgumentException || failure is IllegalStateException ||
                    failure is NoSuchElementException || failure is SecurityException)) throw failure
                unreadable++
                null
            }
        }.sortedWith(compareByDescending<StudioVersion> { it.archiveOrder }.thenByDescending { it.date }.thenBy { it.id })
        LibraryBrowseResult(versions, unreadable)
    }

    fun save(project: String, name: String, record: StudioTaskRecord?, source: SourceInput?,
        outputs: Map<String, File> = emptyMap(), texts: Map<String, String> = emptyMap(),
        packageName: String = "", certificate: String = "", tests: String = "", summary: String = "",
        expectedApk: String? = null, credentials: List<String> = emptyList(),
        publishArchive: ((StudioVersion, () -> Unit) -> Unit)? = null,
    ): StudioVersion = synchronized(lock) {
        require(project.isNotBlank() && outputs.keys.intersect(texts.keys).isEmpty())
        reclaimAbandonedArchives()
        val id = UUID.randomUUID().toString()
        val tmp = root.resolve(".$id")
        check(tmp.mkdirs()) { "无法创建版本目录，请检查可用空间" }
        activeStages.add(id)
        try {
            val hashes = mutableMapOf<String, String>()
            val sizes = mutableMapOf<String, String>()
            val verifyBuffer = ByteArray(HASH_BUFFER_BYTES)
            fun persist(group: String, path: String, expected: String, write: (FileOutputStream) -> Unit) {
                check(ProjectRepositoryContext.allowsDirectory(path))
                val dest = tmp.resolve(group).resolve(studioDigest(path) + if (path.endsWith(".apk")) ".apk" else "")
                dest.parentFile!!.mkdirs()
                FileOutputStream(dest).use { out ->
                    write(out)
                    out.fd.sync()
                }
                check(dest.inputStream().studioHash(verifyBuffer) == expected) { "归档校验失败 · $path" }
                sizes["$group/$path"] = dest.length().toString()
                if (group == "files") hashes[path] = expected
            }
            source?.text?.forEach { (path, text) ->
                check(archiveTextSafe(text, credentials)) { "文件含有凭据 · $path" }
                persist("source", path, source.stamps.getValue(path)) { it.write(text.toByteArray()) }
            }
            texts.forEach { (path, text) ->
                check(ProjectRepositoryContext.allowsFile(path) && archiveTextSafe(text, credentials)) { "无法交付受保护文件 · $path" }
                val bytes = text.toByteArray()
                persist("files", path, bytes.studioDigest()) { it.write(bytes) }
            }
            outputs.forEach { (path, file) ->
                require(path.endsWith(".apk") && !expectedApk.isNullOrEmpty() && packageName.isNotBlank())
                persist("files", path, expectedApk) { out -> file.inputStream().use { it.copyTo(out) } }
            }
            val all = list()
            val projectVersions = all.filter { it.project == project }
            // Old manifests have no ordinal. An intact chain still proves its head;
            // several surviving tips (a legacy fork or deletion) do not prove a parent.
            val previous = projectVersions.firstOrNull { it.archiveOrder != null } ?: run {
                val parents = projectVersions.mapTo(hashSetOf()) { it.previous }
                projectVersions.singleOrNull { it.id !in parents }
            }
            val order = Math.addExact(all.firstOrNull()?.archiveOrder ?: 0L, 1L)
            val version = StudioVersion(id, project, name, record?.changeId.orEmpty(), record?.sessionId.orEmpty(),
                System.currentTimeMillis(), previous?.id.orEmpty(), redactTaskText(summary).take(180), hashes, sizes,
                source?.stamps.orEmpty(), source?.omitted?.joinToString("、")?.take(800) ?: "没有对应的源码快照",
                packageName, certificate, redactTaskText(tests).take(1600), outputs.values.firstOrNull()?.name.orEmpty(),
                archiveOrder = order)
            writeIndex(tmp, version)
            val makeVisible = {
                Files.move(tmp.toPath(), folder(id).toPath(), ATOMIC_MOVE)
                changed()
            }
            if (publishArchive == null) makeVisible() else publishArchive(version, makeVisible)
            version
        } finally {
            activeStages.remove(id)
            if (tmp.exists()) tmp.deleteRecursively()
        }
    }

    private fun writeIndex(dir: File, version: StudioVersion) {
        val next = dir.resolve("version.tmp")
        FileOutputStream(next).use { out ->
            out.write(version.json().toString().toByteArray())
            out.fd.sync()
        }
        Files.move(next.toPath(), dir.resolve("version.json").toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    fun evidence(change: String, file: String, key: String, receipt: String) = synchronized(lock) {
        val version = list().firstOrNull { it.change == change && it.buildFile == file } ?: return@synchronized
        writeIndex(folder(version.id), version.copy(evidence = version.evidence + (key to redactTaskText(receipt).take(6000))))
        changed()
    }

    private fun storedFile(version: StudioVersion, path: String, source: Boolean): File {
        val group = if (source) "source" else "files"
        return folder(version.id).resolve(group).resolve(studioDigest(path) + if (path.endsWith(".apk")) ".apk" else "")
    }

    fun file(version: StudioVersion, path: String, source: Boolean = false): File {
        val expected = (if (source) version.source else version.files).getValue(path)
        val file = storedFile(version, path, source)
        check(file.isFile && file.inputStream().studioHash() == expected) { "版本文件缺失或校验失败 · $path" }
        return file
    }

    /** A missing/corrupt member remains missing. There is no lookup in the live project or another version. */
    fun openOfflinePreviewAssets(version: StudioVersion, path: String, html: String): StudioWebAssetLoad =
        loadStudioWebAssets(path, html) { related, limit ->
            val fromSource = related !in version.files
            val expected = (if (fromSource) version.source else version.files)[related]
                ?: return@loadStudioWebAssets null
            val stored = storedFile(version, related, fromSource)
            try {
                if (!stored.isFile || stored.length() > limit) null
                else stored.inputStream().use { it.readStudioWebAsset(limit) }?.takeIf { it.studioDigest() == expected }
            } catch (_: java.io.IOException) {
                null
            }
        }

    fun screenshot(change: String, buildFile: String, bytes: ByteArray) = synchronized(lock) {
        val v = list().first { it.change == change && it.buildFile == buildFile }
        val hash = bytes.inputStream().studioHash()
        val dir = folder(v.id)
        val image = dir.resolve("$hash.jpg")
        FileOutputStream(image).use { it.write(bytes); it.fd.sync() }
        check(image.inputStream().studioHash() == hash)
        writeIndex(dir, v.copy(evidence = v.evidence + ("window" to hash),
            sizes = v.sizes + ("window" to bytes.size.toString())))
        changed()
        v.evidence["window"]?.takeIf { it != hash && it.matches(Regex("[0-9a-f]{64}")) }?.let { dir.resolve("$it.jpg").delete() }
    }

    fun screenshotFile(v: StudioVersion): File {
        val hash = v.evidence.getValue("window")
        check(hash.matches(Regex("[0-9a-f]{64}")))
        return folder(v.id).resolve("$hash.jpg").also { check(it.inputStream().studioHash() == hash) }
    }

    fun sources(version: StudioVersion): Map<String, String> {
        check(version.restorable) { "没有完整的源码快照" }
        return version.source.mapValues { (path, expected) ->
            val stored = storedFile(version, path, true)
            val length = stored.length()
            // Preserve the streaming verifier for older, larger archives.
            if (length > SOURCE_FILE_BYTES) return@mapValues file(version, path, true).readText()
            val bytes = if (stored.isFile) stored.inputStream().use { it.readSourceBytes(length) } else null
            check(bytes != null && bytes.studioDigest() == expected) { "版本文件缺失或校验失败 · $path" }
            bytes.toString(Charsets.UTF_8)
        }
    }

    fun remove(version: StudioVersion) = synchronized(lock) {
        // The confirmation dialog may outlive the complete listing that opened it.
        check(list().any { it.id == version.id }) { "所选归档已不存在" }
        reclaimAbandonedArchives()
        val dir = folder(version.id)
        val trash = root.resolve(".deleted-${version.id}")
        Files.move(dir.toPath(), trash.toPath(), ATOMIC_MOVE)
        changed()
        check(trash.deleteRecursively()) { "部分文件未能回收" }
    }
    // A killed process never reaches save's finally or the unlink after remove's commit.
    // Only these two exact writer-owned names can be reclaimed; listing remains read-only.
    private fun reclaimAbandonedArchives() {
        for (entry in root.listFiles().orEmpty()) {
            val id = when {
                entry.name.startsWith(".deleted-") -> entry.name.removePrefix(".deleted-")
                entry.name.startsWith(".") -> entry.name.drop(1)
                else -> continue
            }
            if (!archiveId.matches(id) || id in activeStages || !Files.isDirectory(entry.toPath(), NOFOLLOW_LINKS)) continue
            try {
                // No FOLLOW_LINKS: a reference inside an abandoned directory is not its contents.
                Files.walkFileTree(entry.toPath(), object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        Files.delete(file)
                        return FileVisitResult.CONTINUE
                    }
                    override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                        if (error != null) throw error
                        Files.delete(dir)
                        return FileVisitResult.CONTINUE
                    }
                })
            } catch (_: IOException) {
                // Reclamation is best effort. A later write retries anything still present.
            }
        }
    }

    private companion object {
        val lock = Any()
        // The publication callback can re-enter on the same monitor using another library instance.
        val activeStages = mutableSetOf<String>()
        val archiveId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

// Restoration can create or replace files. A version that omits current paths needs a separate copy.
internal fun restoreRemovals(current: Map<String, String>, target: Map<String, String>): Set<String> =
    current.keys - target.keys

internal fun versionConflicts(expected: Map<String, String>, current: Map<String, String>) =
    (expected.keys + current.keys).filter { expected[it] != current[it] }.sorted()

/** The preview is an isolated WebView image. Reject malformed XML and document type declarations before publishing. */
internal fun checkSvgDocument(text: String) {
    require(!text.contains("<!DOCTYPE", ignoreCase = true)) { "SVG 不允许外部声明" }
    var root = false
    val parser = javax.xml.parsers.SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
    // SAX receives decoded characters, not a byte stream: consume only an initial UTF-8
    // signature for validation. Keep the original document unchanged for display and export.
    parser.parse(org.xml.sax.InputSource(text.removePrefix("\uFEFF").reader()), object : org.xml.sax.helpers.DefaultHandler() {
        override fun startElement(uri: String, localName: String, qName: String, attributes: org.xml.sax.Attributes) {
            if (!root) {
                require(localName == "svg" && uri == "http://www.w3.org/2000/svg") { "缺少有效 SVG 根元素或命名空间" }
                root = true
            }
        }
    })
    require(root) { "无法预览空 SVG" }
}
