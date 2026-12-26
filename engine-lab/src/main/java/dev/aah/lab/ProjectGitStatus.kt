package dev.aah.lab

import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.dircache.DirCacheIterator
import org.eclipse.jgit.diff.DiffEntry
import org.eclipse.jgit.diff.DiffFormatter
import org.eclipse.jgit.errors.ConfigInvalidException
import org.eclipse.jgit.lib.AbbreviatedObjectId
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.CoreConfig
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.IndexDiff
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.ObjectReader
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.treewalk.AbstractTreeIterator
import org.eclipse.jgit.treewalk.CanonicalTreeParser
import org.eclipse.jgit.treewalk.EmptyTreeIterator
import org.eclipse.jgit.treewalk.TreeWalk
import org.eclipse.jgit.treewalk.WorkingTreeIterator
import org.eclipse.jgit.treewalk.WorkingTreeOptions
import org.eclipse.jgit.treewalk.filter.PathFilterGroup
import org.eclipse.jgit.treewalk.filter.TreeFilter
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.io.EolStreamTypeUtil
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.UncheckedIOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.time.Instant

internal data class GitStatusEntry(val id: String, val name: String, val directory: Boolean, val size: Long?)

internal data class GitStatusPage(val text: String, val nextOffset: Int? = null)
internal data class ProjectGitDiffPage(val text: String, val nextOffset: Int?, val truncated: Boolean)
internal data class ProjectGitCommit(val id: String, val subject: String, val author: String, val authoredAt: String)
internal data class ProjectGitLogPage(val commits: List<ProjectGitCommit>, val nextOffset: Int?, val truncated: Boolean = false)

internal fun readGitStatusPage(status: String, offset: Int, maxChars: Int): GitStatusPage {
    require(offset in 0..status.length && (offset == status.length || !status[offset].isLowSurrogate())) {
        "Invalid git_status offset. Start at 0 or use the returned offset."
    }
    require(maxChars >= 2)
    if (status.length - offset <= maxChars) return GitStatusPage(status.substring(offset))

    val limit = offset + maxChars
    val lastNewline = status.lastIndexOf('\n', limit - 1)
    val end = when {
        lastNewline >= offset -> lastNewline + 1
        status[limit].isLowSurrogate() -> limit - 1
        else -> limit
    }
    return GitStatusPage(status.substring(offset, end), end)
}

private val gitStatusCommand = Regex("git[ \\t]+status(?:[ \\t]+(?:--short|-s|--porcelain(?:=v1)?))?")

internal fun isGitStatusCommand(script: String): Boolean = gitStatusCommand.matches(script.trim())

/** JGit reads private copies of Git metadata and compares tracked files directly through the provider. */
internal class ProjectGitStatus(
    private val cacheDirectory: File,
    private val list: (GitStatusEntry) -> List<GitStatusEntry>,
    private val open: (GitStatusEntry) -> InputStream,
    private val checkCancelled: () -> Unit,
) {
    private var remainingBytes = 512L * 1024 * 1024
    private var remainingEntries = 100_000
    private val directoryPaths = mutableSetOf<String>()

    fun read(root: GitStatusEntry, includeIgnored: Boolean): String = withRepository(root, "状态") { repository, rootChildren ->
        val index = repository.readDirCache()
        val intentToAdd = mutableMapOf<String, DirCacheEntry>()
        for (position in 0 until index.entryCount) {
            checkCancelled()
            val entry = index.getEntry(position)
            if (entry.fileMode == FileMode.SYMLINK || entry.fileMode == FileMode.GITLINK) {
                throw ProjectAccessException("Git 状态无法通过所选文件提供程序核实符号链接或子模块 ${entry.pathString}")
            }
            if (entry.isIntentToAdd) intentToAdd[entry.pathString] = entry
        }
        val workTree = ProviderTreeIterator(repository, entries(rootChildren, "", setOf(root.id)), patchContents = null)
        val diff = IndexDiff(repository, Constants.HEAD, workTree)
        diff.diff()
        // IndexDiff suppresses assumed/skip-worktree entries and compares the physical
        // placeholder, so it cannot tell whether the logical staged side deleted HEAD.
        val intentInHead = mutableSetOf<String>()
        if (intentToAdd.isNotEmpty()) {
            repository.resolve("${Constants.HEAD}^{tree}")?.let { head ->
                TreeWalk(repository).use { walk ->
                    walk.addTree(head)
                    walk.isRecursive = true
                    walk.filter = PathFilterGroup.createFromStrings(intentToAdd.keys)
                    while (walk.next()) {
                        checkCancelled()
                        if (walk.pathString in intentToAdd) intentInHead += walk.pathString
                    }
                }
            }
        }
        shortStatus(diff, intentToAdd, intentInHead, includeIgnored)
    }

    fun diff(root: GitStatusEntry, staged: Boolean, path: String, offset: Int): ProjectGitDiffPage {
        require(offset in 0..MAX_DIFF_CHARS) { "Git 差异续页位置无效" }
        return withRepository(root, "差异") { repository, rootChildren ->
            val paths = DiffPaths(path, staged)
            val executablePaths = mutableSetOf<String>()
            val index = repository.readDirCache()
            val intents = mutableMapOf<String, ObjectId>()
            for (position in 0 until index.entryCount) {
                checkCancelled()
                val entry = index.getEntry(position)
                if (!paths.allows(entry.pathString, directory = false)) continue
                // SAF exposes bytes, not POSIX permissions. For unstaged patches, use the
                // index's execute bit instead of inventing a mode change for a content edit.
                if (!staged && entry.fileMode == FileMode.EXECUTABLE_FILE) executablePaths += entry.pathString
                if (entry.stage != 0) throw ProjectAccessException("Git 索引中有未合并的文件 ${displayPath(entry.pathString)}，请使用 git_status 查看")
                if (!staged && (entry.fileMode == FileMode.SYMLINK || entry.fileMode == FileMode.GITLINK)) {
                    throw ProjectAccessException("Git 无法通过所选文件提供程序核实符号链接或子模块 ${displayPath(entry.pathString)}")
                }
                if (entry.isIntentToAdd) {
                    intents[entry.pathString] = entry.objectId
                    // Distinguish even an empty working file from its empty placeholder during
                    // the scan. Only this in-memory index changes; never format this sentinel.
                    if (!staged) {
                        if (entry.isSkipWorkTree) entry.isAssumeValid = true // IndexDiffFilter honors this flag.
                        else entry.setObjectId(ObjectId.zeroId())
                    }
                }
            }
            val indexTree = DirCacheIterator(if (staged && intents.isNotEmpty()) {
                // The logical index has no staged content at an intent-to-add path, even if
                // HEAD still has a blob there (git rm --cached, followed by git add -N).
                DirCache.newInCore().apply {
                    val builder = builder()
                    for (position in 0 until index.entryCount) {
                        checkCancelled()
                        val entry = index.getEntry(position)
                        if (!entry.isIntentToAdd) builder.add(entry)
                    }
                    builder.finish()
                }
            } else index)
            val patch = ByteArrayOutputStream()
            WorkingPreviewFormatter(patch).use { formatter ->
                formatter.setRepository(repository)
                formatter.setDetectRenames(false)
                formatter.setBinaryFileThreshold(MAX_PATCH_BLOB_BYTES)
                formatter.setQuotePaths(true)
                formatter.pathFilter = paths
                val entries = if (staged) {
                    repository.newObjectReader().use { reader ->
                        val head = repository.resolve("${Constants.HEAD}^{tree}")
                        val headTree = if (head == null) EmptyTreeIterator() else CanonicalTreeParser().apply { reset(reader, head) }
                        formatter.scan(headTree, indexTree)
                    }
                } else {
                    val documents = entries(rootChildren, "", setOf(root.id), executablePaths)
                    formatter.scan(indexTree, ProviderTreeIterator(repository, documents))
                }

                val text = StringBuilder()
                val readLimit = minOf(MAX_DIFF_CHARS, offset + DIFF_PAGE_CHARS + 2)
                var truncated = false
                fun appendContent(content: String): Boolean {
                    val left = readLimit - text.length
                    if (content.length > left) {
                        val end = if (content[left].isLowSurrogate()) left - 1 else left
                        text.append(content, 0, end)
                        truncated = true
                        return false
                    }
                    text.append(content)
                    return true
                }
                for (entry in entries) {
                    checkCancelled()
                    patch.reset()
                    val intentId = if (staged) null else intents[entry.oldPath]
                    formatter.format(if (intentId != null) WorkingIntentDiff(entry, intentId) else entry)
                    val pathForDisplay = if (entry.newPath == "/dev/null") entry.oldPath else entry.newPath
                    val content = decodeDiff(patch) ?: "[Non-UTF-8 diff omitted for ${displayPath(pathForDisplay)}]\n"
                    if (!appendContent(content)) break
                }
                if (!truncated) for (pathForDisplay in formatter.omittedPaths) {
                    checkCancelled()
                    if (!appendContent("[Working-tree diff omitted for ${displayPath(pathForDisplay)}: automatic line-ending conversion could not be verified]\n")) break
                }
                val page = readGitStatusPage(text.toString(), offset, DIFF_PAGE_CHARS)
                ProjectGitDiffPage(page.text, page.nextOffset, truncated && readLimit == MAX_DIFF_CHARS && page.nextOffset == null)
            }
        }
    }

    /** Native Git shows a present intent as a new file and a missing intent as a deleted empty file. */
    private class WorkingIntentDiff(entry: DiffEntry, placeholderId: ObjectId) : DiffEntry() {
        init {
            val missing = entry.newMode == FileMode.MISSING
            changeType = if (missing) ChangeType.DELETE else ChangeType.ADD
            oldPath = if (missing) entry.oldPath else DEV_NULL
            oldMode = if (missing) entry.oldMode else FileMode.MISSING
            oldId = AbbreviatedObjectId.fromObjectId(if (missing) placeholderId else ObjectId.zeroId())
            newPath = entry.newPath
            newMode = entry.newMode
            newId = entry.newId
            diffAttribute = entry.diffAttribute
        }
    }

    fun log(root: GitStatusEntry, limit: Int, offset: Int): ProjectGitLogPage {
        require(limit in 1..50 && offset in 0 until MAX_LOG_COMMITS) { "Git 历史请求的条数或续页位置无效" }
        return withRepository(root, "历史") { repository, _ ->
            val head = repository.resolve(Constants.HEAD) ?: return@withRepository ProjectGitLogPage(emptyList(), null)
            RevWalk(repository).use { walk ->
                walk.setRetainBody(false)
                walk.markStart(walk.parseCommit(head))
                repeat(offset) {
                    checkCancelled()
                    if (walk.next() == null) return@withRepository ProjectGitLogPage(emptyList(), null)
                }
                val commits = mutableListOf<ProjectGitCommit>()
                repeat(minOf(limit, MAX_LOG_COMMITS - offset)) {
                    checkCancelled()
                    val commit = walk.next() ?: return@withRepository ProjectGitLogPage(commits, null)
                    walk.parseBody(commit)
                    val author = commit.authorIdent
                    commits += ProjectGitCommit(
                        commit.name,
                        logText(commit.shortMessage, 200),
                        logText(author?.name.orEmpty(), 100),
                        author?.whenAsInstant?.toString().orEmpty(),
                    )
                    commit.disposeBody()
                }
                val next = offset + commits.size
                checkCancelled()
                val more = walk.next() != null
                ProjectGitLogPage(commits, next.takeIf { more && it < MAX_LOG_COMMITS }, more && next == MAX_LOG_COMMITS)
            }
        }
    }

    private inner class DiffPaths(private val prefix: String, private val staged: Boolean) : TreeFilter() {
        fun allows(path: String, directory: Boolean): Boolean {
            if (path.length > 1024 || path.count { it == '/' } >= 40) return false
            if (prefix.isNotEmpty() && path != prefix && !path.startsWith("$prefix/") &&
                (!directory || !prefix.startsWith("$path/"))) return false
            return if (directory) ProjectRepositoryContext.allowsDirectory(path) else ProjectRepositoryContext.allowsFile(path)
        }

        override fun include(walk: TreeWalk): Boolean {
            checkCancelled()
            return allows(walk.pathString, walk.isSubtree) && (staged || walk.getFileMode(0) != FileMode.MISSING)
        }

        override fun shouldBeRecursive(): Boolean = true
        override fun clone(): TreeFilter = this
    }

    private inline fun <T> withRepository(
        root: GitStatusEntry,
        operation: String,
        read: (Repository, Map<String, GitStatusEntry>) -> T,
    ): T {
        val rootChildren = children(root)
        val git = rootChildren[Constants.DOT_GIT]
            ?: throw ProjectAccessException("所选目录中没有可读取的 .git 目录")
        if (!git.directory) throw ProjectAccessException("此 Git 工作区使用外部 .git 元数据，请选择包含完整 .git 目录的项目")
        val snapshot = ProjectBuildSnapshot(Files.createTempDirectory(cacheDirectory.toPath(), "git-read-").toFile())
        return snapshot.use {
            val gitDir = snapshot.root.resolve(Constants.DOT_GIT).apply { mkdir() }
            try {
                prepareGitDirectory(git, gitDir)
                // JGit's default system config discovery could launch a host git executable.
                FS.DETECTED.setGitSystemConfig(null)
                FileRepositoryBuilder().setGitDir(gitDir).setWorkTree(snapshot.root).setMustExist(true).build()
                    .use { repository -> read(repository, rootChildren) }
            } catch (error: UncheckedIOException) {
                throw error.cause ?: error
            } catch (error: ProjectAccessException) {
                throw error
            } catch (error: IOException) {
                throw ProjectAccessException("无法读取完整的 Git $operation：${error.message.orEmpty()}", error)
            } catch (error: ConfigInvalidException) {
                throw ProjectAccessException("无法读取 Git 配置：${error.message.orEmpty()}", error)
            }
        }
    }

    private fun prepareGitDirectory(git: GitStatusEntry, target: File) {
        val metadata = children(git)
        if (metadata.keys.any { it in setOf("commondir", "reftable", "config.worktree") }) {
            throw ProjectAccessException("此 Git 工作区使用当前文件提供程序无法核实的引用或共享元数据格式")
        }
        val config = Config()
        metadata["config"]?.let { config.fromText(readControlFile(it, ".git/config")) }
        val objectFormat = config.getString("extensions", null, "objectFormat")
        if (config.getInt("core", "repositoryFormatVersion", 0) > 1 ||
            (objectFormat != null && objectFormat != "sha1") || config.getString("extensions", null, "refStorage") != null
        ) {
            throw ProjectAccessException("此 Git 仓库使用当前无法读取的对象或引用格式")
        }

        val safeConfig = Config()
        safeConfig.setBoolean("core", null, "fileMode", false)
        safeConfig.setEnum("core", null, "autocrlf", config.getEnum("core", null, "autocrlf", CoreConfig.AutoCRLF.FALSE))
        safeConfig.setEnum("core", null, "eol", config.getEnum("core", null, "eol", CoreConfig.EOL.NATIVE))
        safeConfig.setString("core", null, "excludesFile", target.resolve("empty-ignore").absolutePath)
        for (filter in config.getSubsections("filter")) {
            if (config.getString("filter", filter, "clean") != null || config.getString("filter", filter, "process") != null) {
                safeConfig.setString("filter", filter, "clean", "disabled")
            }
        }
        target.resolve("config").writeText(safeConfig.toText())

        val head = metadata[Constants.HEAD] ?: throw ProjectAccessException(".git 缺少 HEAD 文件")
        copyReference(git, head, Constants.HEAD, target, mutableSetOf())
        // Reuse one scratch buffer within this snapshot. Each provider stream still
        // receives the same reads and byte accounting (including the EOF check).
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        for (name in listOf("index", "packed-refs", "shallow"))
            metadata[name]?.let { copy(it, target.resolve(name), ".git/$name", buffer) }
        metadata["info"]?.let { info ->
            val files = children(info)
            val localInfo = target.resolve("info")
            if ("exclude" in files || "attributes" in files) localInfo.mkdir()
            for (name in listOf("exclude", "attributes"))
                files[name]?.let { copy(it, localInfo.resolve(name), ".git/info/$name", buffer) }
        }

        val objects = metadata["objects"] ?: throw ProjectAccessException(".git 缺少对象目录")
        val objectDirectories = children(objects)
        objectDirectories["info"]?.let { info ->
            if ("alternates" in children(info)) throw ProjectAccessException("Git 对象存放在所选目录之外")
        }
        target.resolve("objects").mkdir()
        for ((prefix, directory) in objectDirectories) {
            val allowed = when {
                prefix == "pack" -> PACK_NAME
                LOOSE_DIRECTORY.matches(prefix) -> LOOSE_NAME
                else -> continue
            }
            val objectsInDirectory = children(directory).filterKeys(allowed::matches)
            if (prefix == "pack" && objectsInDirectory.keys.any {
                    val other = if (it.endsWith(".pack")) it.removeSuffix(".pack") + ".idx" else it.removeSuffix(".idx") + ".pack"
                    other !in objectsInDirectory
                }
            ) throw ProjectAccessException(".git 对象包缺少对应的索引或数据文件")
            if (objectsInDirectory.isEmpty()) continue
            val local = target.resolve("objects/$prefix").apply { mkdir() }
            for ((name, document) in objectsInDirectory)
                copy(document, local.resolve(name), ".git/objects/$prefix/$name", buffer)
        }
    }

    private fun copyReference(
        git: GitStatusEntry,
        document: GitStatusEntry,
        path: String,
        target: File,
        visited: MutableSet<String>,
    ) {
        if (visited.size == 5 || !visited.add(path)) throw ProjectAccessException("Git HEAD 包含循环或过深的符号引用")
        val value = readControlFile(document, ".git/$path").trim()
        if (!ObjectId.isId(value)) {
            val reference = value.removePrefix("ref: ")
            if (reference == value || !reference.startsWith("refs/") || reference.count { it == '/' } > 30 ||
                !Repository.isValidRefName(reference) || reference.split('/').any { !safeName(it) }
            ) throw ProjectAccessException(".git/$path 包含无效的 SHA-1 对象 ID 或引用")
            var referenced: GitStatusEntry? = git
            for (segment in reference.split('/')) referenced = referenced?.let { children(it)[segment] }
            referenced?.let { copyReference(git, it, reference, target, visited) }
        }
        val local = target.resolve(path)
        local.parentFile?.mkdirs()
        local.writeText("$value\n")
    }

    private fun readControlFile(document: GitStatusEntry, path: String): String = stream(document, path).use {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            if (output.size() + count > 1024 * 1024) throw ProjectAccessException("Git 元数据 $path 超过读取上限")
            output.write(buffer, 0, count)
        }
        output.toByteArray().toString(Charsets.UTF_8).removePrefix("\uFEFF")
    }

    private fun copy(document: GitStatusEntry, target: File, path: String, buffer: ByteArray) {
        stream(document, path).use { source ->
            target.outputStream().use { output ->
                while (true) {
                    val size = source.read(buffer)
                    if (size < 0) break
                    output.write(buffer, 0, size)
                }
            }
        }
    }

    private fun children(directory: GitStatusEntry): Map<String, GitStatusEntry> {
        checkCancelled()
        if (!directory.directory) throw ProjectAccessException("Git 无法读取目录 ${directory.name}")
        return buildMap {
            for (entry in list(directory)) {
                if (!safeName(entry.name) || put(entry.name, entry) != null) {
                    throw ProjectAccessException("Git 工作区存在无效或重复的文件名 ${entry.name}")
                }
                if (--remainingEntries < 0) throw ProjectAccessException("Git 工作区超过 100000 个项目的检查上限")
            }
        }
    }

    private fun entries(
        documents: Map<String, GitStatusEntry>,
        prefix: String,
        ancestors: Set<String>,
        executablePaths: Set<String> = emptySet(),
    ): Array<WorkingTreeIterator.Entry> =
        documents.values.filterNot { it.name == Constants.DOT_GIT }.map { document ->
            val path = prefix + document.name
            if (document.directory) directoryPaths += path
            ProviderFile(document, path, ancestors, executablePaths)
        }.toTypedArray()

    private fun stream(document: GitStatusEntry, path: String): InputStream {
        checkCancelled()
        if (document.directory) throw ProjectAccessException("Git 需要读取文件 $path")
        return object : FilterInputStream(open(document)) {
            private var bytesRead = 0L

            private fun record(count: Long) {
                if (count < 0 && document.size != null && bytesRead != document.size) {
                    throw ProjectAccessException("读取期间 Git 工作区文件发生变化：$path")
                }
                if (count <= 0) return
                bytesRead += count
                remainingBytes -= count
                if (remainingBytes < 0) throw ProjectAccessException("Git 工作区超过 512 MiB 的读取上限")
            }

            override fun read(): Int {
                checkCancelled()
                return super.read().also { record(if (it < 0) -1 else 1) }
            }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                checkCancelled()
                return super.read(bytes, offset, length).also { record(it.toLong()) }
            }

            override fun skip(count: Long): Long {
                checkCancelled()
                return super.skip(count).also(::record)
            }
        }
    }

    private inner class ProviderFile(
        val document: GitStatusEntry,
        val path: String,
        val ancestors: Set<String>,
        val executablePaths: Set<String>,
    ) : WorkingTreeIterator.Entry() {
        private val size by lazy {
            document.size ?: propagateReadError {
                stream(document, path).use { input ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                    }
                    total
                }
            }
        }

        override fun getName(): String = document.name
        override fun getMode(): FileMode = when {
            document.directory -> FileMode.TREE
            path in executablePaths -> FileMode.EXECUTABLE_FILE
            else -> FileMode.REGULAR_FILE
        }
        override fun getLength(): Long = if (document.directory) 0 else size
        override fun getLastModifiedInstant(): Instant = Instant.EPOCH

        // Watch JGit's existing reads; do not reopen every tracked file or buffer its body.
        var watchLength: Long? = null
        var rawBinaryId: ObjectId? = null

        // JGit otherwise turns blob read failures into object ID zero and reports a modification.
        override fun openInputStream(): InputStream = propagateReadError {
            object : FilterInputStream(stream(document, path)) {
                private val witness = watchLength?.let { length -> GitAutoPreviewWitness(length) { rawBinaryId = it } }
                override fun read(): Int = propagateReadError {
                    super.read().also { if (it >= 0) witness?.read(it) }
                }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int = propagateReadError {
                    super.read(bytes, offset, length).also { if (it > 0) witness?.read(bytes, offset, it) }
                }
                override fun skip(count: Long): Long = propagateReadError { super.skip(count) }
            }
        }
    }

    private data class PatchContent(val type: CoreConfig.EolStreamType, val length: Long, val id: ObjectId)

    /** Omission evidence is local to one scan, including paths JGit incorrectly called clean. */
    private inner class WorkingPreviewFormatter(output: ByteArrayOutputStream) : DiffFormatter(output) {
        val omittedPaths = sortedSetOf<String>()

        override fun scan(a: AbstractTreeIterator, b: AbstractTreeIterator) =
            if (b !is ProviderTreeIterator) super.scan(a, b) else {
                b.omitted = omittedPaths
                super.scan(a, b).filterNot { it.newPath in omittedPaths }
            }
    }

    private inner class ProviderTreeIterator : WorkingTreeIterator {
        private val patchContents: MutableMap<String, PatchContent>?
        var omitted: MutableSet<String>? = null

        constructor(repository: Repository, entries: Array<Entry>, patchContents: MutableMap<String, PatchContent>? = mutableMapOf()) :
            super(repository.config.get(WorkingTreeOptions.KEY)) {
            this.patchContents = patchContents
            init(entries)
            initRootIterator(repository)
        }

        constructor(parent: ProviderTreeIterator, entries: Array<Entry>) : super(parent) {
            patchContents = parent.patchContents
            omitted = parent.omitted
            init(entries)
        }

        override fun createSubtreeIterator(reader: ObjectReader?): AbstractTreeIterator {
            if (!walksIgnoredDirectories() && isEntryIgnored && dirCacheIterator == null) return createEmptyTreeIterator()
            val entry = current() as ProviderFile
            if (entry.document.id in entry.ancestors || entry.ancestors.size >= 80) {
                throw ProjectAccessException("Git 工作区目录包含循环引用或层级过深：${entry.path}")
            }
            return ProviderTreeIterator(this, entries(
                children(entry.document), entry.path + "/", entry.ancestors + entry.document.id, entry.executablePaths,
            ))
        }

        override fun compareMetadata(entry: DirCacheEntry): MetadataDiff = when {
            entry.isAssumeValid -> MetadataDiff.EQUAL
            (entry.rawMode and FileMode.TYPE_MASK) != (entryRawMode and FileMode.TYPE_MASK) -> MetadataDiff.DIFFER_BY_METADATA
            else -> MetadataDiff.DIFFER_BY_TIMESTAMP // SAF metadata cannot be compared to the repository's stat cache.
        }

        // DiffFormatter compares with an index/attribute-aware walk, then reopens each
        // changed path with a worktree-only walk. Keep the check-in conversion and byte
        // length from the comparison, not the checkout bytes or a global newline rule.
        override fun isModified(entry: DirCacheEntry?, forceContentCheck: Boolean, reader: ObjectReader?): Boolean {
            val file = current() as? ProviderFile
            // A status walk has no formatter, but the same complete stream can prove that an
            // automatic text guess missed a real modification. Do not open the file again.
            val statusOnly = patchContents == null
            if (file != null && entry != null && !entry.isAssumeValid && !entry.isSkipWorkTree &&
                entryFileMode != FileMode.TREE &&
                (omitted != null || (statusOnly && eolStreamType == CoreConfig.EolStreamType.AUTO_LF))) {
                file.watchLength = entryLength
            }
            val modified = super.isModified(entry, forceContentCheck, reader)
            if (modified && patchContents != null && entry != null && entryFileMode != FileMode.TREE) {
                getCleanFilterCommand() // refuse any external clean filter before remembering the built-in conversion
                val length = super.getEntryContentLength()
                // Check-in EOL conversion only removes CR bytes. An unchanged length
                // also covers JGit preserving the original bytes for binary input.
                val type = if (length == entryLength) CoreConfig.EolStreamType.DIRECT else eolStreamType
                patchContents[entryPathString] = PatchContent(type, length, entryObjectId)
            }
            val rawId = file?.rawBinaryId
            if (rawId != null && entry != null && eolStreamType == CoreConfig.EolStreamType.AUTO_LF) {
                // With NUL or a lone CR Git keeps the complete raw blob. If the index already
                // holds those exact bytes, avoid even an ambiguous-file notice for a clean file.
                // Do not publish a speculative ID when the prefix-based conversion disagrees.
                if (rawId == entry.objectId) return false
                if (statusOnly) return true // The complete unconverted bytes differ from the index.
                // A small binary file classified correctly by JGit can use the normal preview.
                if (modified && rawId == patchContents[entryPathString]?.id) return true
                omitted?.add(entryPathString)
            }
            return modified
        }

        override fun getEntryContentLength(): Long =
            patchContents?.get(entryPathString)?.length ?: super.getEntryContentLength()

        override fun openEntryStream(): InputStream {
            val content = patchContents?.get(entryPathString) ?: return super.openEntryStream()
            // SAF can hand back different bytes on the second open. Do not let the
            // formatter truncate a longer stream to the old length, or label new bytes
            // with an obsolete blob ID. JGit omits blobs over the display threshold.
            check(content.length in 0L..MAX_PATCH_BLOB_BYTES.toLong())
            val bytes = ByteArray(content.length.toInt())
            EolStreamTypeUtil.wrapInputStream(current().openInputStream(), content.type).use { input ->
                var used = 0
                while (used < bytes.size) {
                    val count = input.read(bytes, used, bytes.size - used)
                    if (count < 1) changedPatch()
                    used += count
                }
                if (input.read() != -1) changedPatch()
            }
            if (ObjectInserter.Formatter().use { it.idFor(Constants.OBJ_BLOB, bytes) } != content.id) changedPatch()
            return bytes.inputStream()
        }

        private fun changedPatch(): Nothing {
            throw ProjectAccessException("读取期间 Git 工作区文件发生变化：$entryPathString，请重新读取差异")
        }

        override fun getCleanFilterCommand(): String? {
            if (super.getCleanFilterCommand() != null) {
                throw UncheckedIOException(ProjectAccessException("Git 工作区文件 ${entryPathString} 需要运行外部内容过滤器"))
            }
            return null
        }
    }

    private fun shortStatus(
        diff: IndexDiff,
        intentToAdd: Map<String, DirCacheEntry>,
        intentInHead: Set<String>,
        includeIgnored: Boolean,
    ): String = buildList {
        val tracked = diff.added + diff.changed + diff.removed + diff.modified + diff.missing + diff.conflicting + intentToAdd.keys
        for (path in tracked.sorted()) {
            val conflict = when (diff.conflictingStageStates[path]) {
                IndexDiff.StageState.BOTH_DELETED -> "DD"
                IndexDiff.StageState.ADDED_BY_US -> "AU"
                IndexDiff.StageState.DELETED_BY_THEM -> "UD"
                IndexDiff.StageState.ADDED_BY_THEM -> "UA"
                IndexDiff.StageState.DELETED_BY_US -> "DU"
                IndexDiff.StageState.BOTH_ADDED -> "AA"
                IndexDiff.StageState.BOTH_MODIFIED -> "UU"
                null -> null
            }
            val staged = when {
                path in intentToAdd -> if (path in intentInHead) 'D' else ' '
                path in diff.added -> 'A'
                path in diff.changed -> 'M'
                path in diff.removed -> 'D'
                else -> ' '
            }
            val intent = intentToAdd[path]
            val unstaged = when {
                intent != null && (intent.isAssumeValid || intent.isSkipWorkTree) -> ' '
                path in diff.missing -> 'D'
                path in intentToAdd -> 'A'
                path in diff.modified -> 'M'
                else -> ' '
            }
            if (conflict != null || staged != ' ' || unstaged != ' ') add("${conflict ?: "$staged$unstaged"} ${displayPath(path)}")
        }
        for (path in (diff.untracked - diff.ignoredNotInIndex).sorted()) add("?? ${displayPath(path)}")
        if (includeIgnored) for (path in diff.ignoredNotInIndex.sorted()) {
            add("!! ${displayPath(if (path in directoryPaths) "$path/" else path)}")
        }
    }.joinToString("\n")

    private companion object {
        const val MAX_PATCH_BLOB_BYTES = 512 * 1024
        const val MAX_DIFF_CHARS = 1_000_000
        const val DIFF_PAGE_CHARS = 6_000
        const val MAX_LOG_COMMITS = 10_000
        val LOOSE_DIRECTORY = Regex("[a-f0-9]{2}")
        val LOOSE_NAME = Regex("[a-f0-9]{38}")
        val PACK_NAME = Regex("pack-[a-f0-9]{40}\\.(pack|idx)")

        fun decodeDiff(output: ByteArrayOutputStream): String? = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(output.toByteArray())).toString().takeIf { text ->
                text.none { it.isISOControl() && it !in "\t\r\n\u000C" }
            }
        } catch (_: CharacterCodingException) {
            null
        }

        fun logText(text: String, limit: Int): String {
            val end = minOf(text.length, limit)
            val boundary = if (text.getOrNull(end)?.isLowSurrogate() == true) end - 1 else end
            return buildString(boundary) {
                for (index in 0 until boundary) {
                    val char = text[index]
                    append(if (char.isISOControl()) ' ' else char)
                }
            }
        }

        fun safeName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." &&
            '/' !in name && '\\' !in name && ':' !in name && '\u0000' !in name

        fun displayPath(path: String): String = if (path.any { it.isISOControl() || it == '"' || it == '\\' || it == ' ' }) buildString {
            append('"')
            for (ch in path) append(
                when (ch) {
                    '\n' -> "\\n"
                    '\r' -> "\\r"
                    '\t' -> "\\t"
                    '"', '\\' -> "\\$ch"
                    else -> if (ch.isISOControl()) "\\${ch.code.toString(8).padStart(3, '0')}" else ch.toString()
                },
            )
            append('"')
        } else path

        inline fun <T> propagateReadError(block: () -> T): T = try {
            block()
        } catch (error: IOException) {
            throw UncheckedIOException(error)
        }
    }
}
