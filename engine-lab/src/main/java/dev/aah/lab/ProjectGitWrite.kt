package dev.aah.lab

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.errors.GitAPIException
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.dircache.DirCacheIterator
import org.eclipse.jgit.errors.DirCacheNameConflictException
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.CoreConfig
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.IndexDiff
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.ObjectReader
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.treewalk.AbstractTreeIterator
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
import java.nio.file.Files
import java.time.Instant

internal data class ProjectGitCommitResult(
    val id: String,
    val committed: List<String>,
    val excluded: List<String>,
    val unselected: List<String>,
)

/** .git was only partly updated. A human reconciles the repository; nothing retries or cleans up. */
internal class ProjectGitRepositoryUncertain(message: String, cause: Throwable?) : ProjectAccessException(message, cause)

/** Commits the provider's working tree inside a private copy of .git, then writes the changed metadata back. */
internal class ProjectGitWrite(
    private val cacheDirectory: File,
    private val list: (GitStatusEntry) -> List<GitStatusEntry>,
    private val open: (GitStatusEntry) -> InputStream,
    private val write: (String, ByteArray) -> Unit,
    private val checkCancelled: () -> Unit,
    private val repositoryKey: String = "",
) {
    private var remainingBytes = 512L * 1024 * 1024
    private var remainingEntries = 100_000
    private val copied = mutableSetOf<String>()
    private val originals = mutableMapOf<String, ByteArray>()
    private val referenceOriginals = mutableMapOf<String, ByteArray>()
    private val referencePaths = mutableSetOf<String>()
    private val worktreeFiles = mutableMapOf<String, GitStatusEntry>()
    private val worktreeDirectories = mutableSetOf<String>()

    fun plan(root: GitStatusEntry, request: GitCommitRequest): GitCommitPlan =
        withSnapshot(root, request) { _, git, review, _ ->
            val files = review.snapshot.files
            if (files.none { !it.excluded }) throw ProjectAccessException(
                if (files.any { it.worktreeUnavailable != null })
                    "没有可提交的版本；" + files.filter { it.worktreeUnavailable != null }.take(5)
                        .joinToString { "${it.path}：${it.worktreeUnavailable}" }
                else if (files.isEmpty()) "所选工程没有可提交的改动"
                else "所有改动都受保护，未提交：${files.take(20).joinToString { it.path }}",
            )
            verifyControls(root, git)
            GitCommitPlan(review.snapshot)
        }

    fun commit(root: GitStatusEntry, request: GitCommitRequest, approved: GitCommitApproval): ProjectGitCommitResult {
        approved.consume()
        if (approved.snapshot.request != request.digest) throw ToolApprovalDenied("Git 提交参数已变化，请重新确认")
        return withSnapshot(root, request) { repository, git, review, identity ->
            if (review.snapshot != approved.snapshot) changed()
            val result = createCommit(repository, review, approved.selected, request.message, identity)
            writeBack(root, git, repository.directory, result, approved)
            result
        }
    }

    private fun changed(): Nothing = throw ProjectAccessException(
        "Git 仓库、HEAD、索引或文件内容在审批后发生变化，本次未提交，请重新确认",
    )

    // Only digests and file choices survive the dialog. Reopen SAF and rebuild the snapshot after approval.
    private fun <T> withSnapshot(
        root: GitStatusEntry,
        request: GitCommitRequest,
        action: (Repository, GitStatusEntry, Review, PersonIdent) -> T,
    ): T {
        val identity = requireIdentity(request.authorName, request.authorEmail)
        val message = request.message
        require(message.isNotBlank() && message.length <= MAX_MESSAGE_CHARS && message.none { it.isISOControl() && it !in "\t\r\n" }) {
            "Git 提交说明须为 1 至 $MAX_MESSAGE_CHARS 个字符的非空文本"
        }
        remainingBytes = 512L * 1024 * 1024
        remainingEntries = 100_000
        copied.clear()
        originals.clear()
        referenceOriginals.clear()
        referencePaths.clear()
        worktreeFiles.clear()
        worktreeDirectories.clear()
        val rootChildren = children(root)
        val git = rootChildren[Constants.DOT_GIT]
            ?: throw ProjectAccessException("所选目录中没有可读取的 .git 目录")
        if (!git.directory) throw ProjectAccessException("此 Git 工作区使用外部 .git 元数据，请选择包含完整 .git 目录的项目")
        val snapshot = ProjectBuildSnapshot(Files.createTempDirectory(cacheDirectory.toPath(), "git-write-").toFile())
        return snapshot.use {
            val gitDir = snapshot.root.resolve(Constants.DOT_GIT).apply { mkdir() }
            try {
                prepareGitDirectory(git, gitDir)
                recordSnapshot(gitDir)
                // JGit's default system config discovery could launch a host git executable.
                FS.DETECTED.setGitSystemConfig(null)
                FileRepositoryBuilder().setGitDir(gitDir).setWorkTree(snapshot.root).setMustExist(true).build()
                    .use { repository ->
                        val review = review(repository, root, rootChildren, git, request)
                        action(repository, git, review, identity)
                    }
            } catch (error: UncheckedIOException) {
                throw error.cause ?: error
            } catch (error: ProjectAccessException) {
                throw error
            } catch (error: GitAPIException) {
                throw ProjectAccessException("无法创建 Git 提交：${error.message.orEmpty()}", error)
            } catch (error: IOException) {
                throw ProjectAccessException("无法读取或写入完整的 Git 提交：${error.message.orEmpty()}", error)
            }
        }
    }

    private class Review(
        val snapshot: GitCommitSnapshot,
        val index: Map<String, DirCacheEntry>,
        val staged: Map<String, DirCacheEntry?>,
        val checkinTypes: Map<String, CoreConfig.EolStreamType?>,
    )

    private fun review(
        repository: Repository,
        root: GitStatusEntry,
        rootChildren: Map<String, GitStatusEntry>,
        git: GitStatusEntry,
        request: GitCommitRequest,
    ): Review {
        val entries = LinkedHashMap<String, DirCacheEntry>()
        val intentToAdd = mutableSetOf<String>()
        val index = repository.readDirCache()
        for (position in 0 until index.entryCount) {
            checkCancelled()
            val entry = index.getEntry(position)
            if (entry.stage != 0) throw ProjectAccessException("Git 索引中有未合并的文件 ${entry.pathString}，请先在外部解决冲突")
            if (entry.fileMode == FileMode.SYMLINK || entry.fileMode == FileMode.GITLINK) {
                throw ProjectAccessException("Git 无法通过所选文件提供程序核实符号链接或子模块 ${entry.pathString}")
            }
            if (entry.isIntentToAdd) intentToAdd += entry.pathString
            entries[entry.pathString] = entry
        }
        requireMatchingPathTypes(repository, entries)
        val diff = IndexDiff(repository, Constants.HEAD, ProviderTreeIterator(repository, treeEntries(rootChildren, "", setOf(root.id))))
        diff.diff()
        requireMatchingWorkingTreePathTypes(repository)
        val staged = stagedDifferences(repository, index, entries)
        val untracked = diff.untracked - diff.ignoredNotInIndex
        val unstaged = diff.modified + diff.missing + untracked + intentToAdd
        val workingPaths = unstaged.filter { it in worktreeFiles && ProjectRepositoryContext.allowsFile(it) &&
            entries[it]?.let { entry -> entry.isAssumeValid || entry.isSkipWorkTree } != true }
        val checkinTypes = checkinTypes(repository, root, rootChildren, index, workingPaths)
        val files = ObjectInserter.Formatter().use { formatter ->
            (staged.keys + unstaged).sorted().mapNotNull { path ->
                checkCancelled()
                val entry = entries[path]
                val head = if (path in staged) staged[path] else entry
                val excluded = !ProjectRepositoryContext.allowsFile(path)
                val stagedChange = if (path !in staged || path in intentToAdd) null else when {
                    entry == null -> GitCommitChange.DELETE
                    head == null -> GitCommitChange.ADD
                    else -> GitCommitChange.MODIFY
                }
                val document = worktreeFiles[path]
                // A working copy that cannot be checked in here is not a selectable version.
                // It must not hide a perfectly usable staged copy or block unrelated files.
                var unavailable = when {
                    document == null || excluded -> null
                    path in checkinTypes && checkinTypes[path] == null -> "工作区需要外部内容过滤器"
                    else -> null
                }
                val bytes = if (document != null && !excluded && unavailable == null) {
                    readIfWithinBlobLimit(document, path).also { if (it == null) unavailable = "工作区超过 16 MiB 的单文件上限" }
                } else null
                val workingChange = when {
                    unavailable != null -> null
                    path !in unstaged || entry?.isAssumeValid == true || entry?.isSkipWorkTree == true -> null
                    document == null -> if (head == null) null else GitCommitChange.DELETE
                    head == null -> GitCommitChange.ADD
                    bytes != null && (entry?.fileMode ?: head.fileMode) == head.fileMode && checkinTypes[path]?.let {
                        formatter.idFor(Constants.OBJ_BLOB, checkinBytes(bytes, it)) == head.objectId
                    } == true -> null
                    else -> GitCommitChange.MODIFY
                }
                if (stagedChange == null && workingChange == null && unavailable == null) return@mapNotNull null
                GitCommitFile(path, stagedChange, workingChange, bytes?.studioDigest(), path in untracked,
                    path in unstaged, excluded || (unavailable != null && stagedChange == null), unavailable)
            }
        }
        val head = repository.resolve(Constants.HEAD)?.name
        val controls = studioDigest(buildString {
            append(head)
            // The same provider bytes can represent a different Git blob if the project changes its EOL policy.
            for ((path, type) in checkinTypes.toSortedMap()) {
                append('\u0000').append(path).append('\u0000').append(type?.name ?: "external-filter")
            }
            for ((path, bytes) in (originals + referenceOriginals).toSortedMap()) {
                append('\u0000').append(path).append('\u0000').append(bytes.studioDigest())
            }
        })
        val repositoryId = studioDigest(listOf(repositoryKey, root.id, git.id).joinToString("\u0000"))
        val snapshot = GitCommitSnapshot(repositoryId, repository.fullBranch.orEmpty(), head, controls, request.digest, files)
        return Review(snapshot, entries, staged, checkinTypes)
    }

    /** Resolve built-in check-in conversion with both SAF attributes and the existing index, as Git add does. */
    private fun checkinTypes(
        repository: Repository,
        root: GitStatusEntry,
        children: Map<String, GitStatusEntry>,
        index: DirCache,
        paths: List<String>,
    ): Map<String, CoreConfig.EolStreamType?> {
        if (paths.isEmpty()) return emptyMap()
        val types = mutableMapOf<String, CoreConfig.EolStreamType?>()
        TreeWalk(repository).use { walk ->
            walk.operationType = TreeWalk.OperationType.CHECKIN_OP
            val cached = walk.addTree(DirCacheIterator(index))
            val work = ProviderTreeIterator(repository, treeEntries(children, "", setOf(root.id)))
            work.setDirCacheIterator(walk, cached)
            val wt = walk.addTree(work)
            walk.setRecursive(true)
            walk.setFilter(PathFilterGroup.createFromStrings(paths))
            while (walk.next()) {
                checkCancelled()
                val item = walk.getTree(wt, ProviderTreeIterator::class.java) ?: changed()
                if (item.entryFileMode == FileMode.TREE) changed()
                // Untracked files with external filters must not prevent an unrelated staged-only commit.
                types[walk.pathString] = if (item.requiresExternalFilter()) null else item.eolStreamType
            }
        }
        if (types.size != paths.size) changed()
        return types
    }

    private fun checkinBytes(bytes: ByteArray, type: CoreConfig.EolStreamType): ByteArray {
        if (type == CoreConfig.EolStreamType.DIRECT) return bytes
        // AUTO is intentionally conservative. JGit probes a prefix, but binary markers may
        // occur later in a normal asset. Check the complete, already bounded provider bytes.
        val conversion = if (type == CoreConfig.EolStreamType.AUTO_LF) {
            if (isAutoBinary(bytes)) return bytes
            CoreConfig.EolStreamType.TEXT_LF
        } else type
        return EolStreamTypeUtil.wrapInputStream(bytes.inputStream(), conversion).use { it.readBytes() }
    }

    private fun isAutoBinary(bytes: ByteArray): Boolean {
        var printable = 0
        var nonprintable = 0
        var i = 0
        while (i < bytes.size) {
            when (bytes[i++].toInt() and 0xff) {
                0 -> return true
                13 -> if (i < bytes.size && bytes[i] == 10.toByte()) i++ else return true
                10 -> Unit
                8, 9, 12, 27 -> printable++
                // Git's auto text detection excludes one trailing DOS EOF from its control count.
                26 -> if (i != bytes.size) nonprintable++
                in 1..31, 127 -> nonprintable++
                else -> printable++
            }
        }
        return nonprintable > (printable shr 7)
    }

    private fun createCommit(
        repository: Repository,
        review: Review,
        selected: Map<String, GitCommitSource>,
        message: String,
        identity: PersonIdent,
    ): ProjectGitCommitResult {
        // The private commit tree starts at HEAD. The provider index starts at the user's original index.
        val tree = review.index.toMutableMap()
        val finalIndex = review.index.toMutableMap()
        for ((path, head) in review.staged) {
            if (selected[path] == GitCommitSource.STAGED) continue
            if (head == null) tree.remove(path) else tree[path] = head
        }
        repository.newObjectInserter().use { inserter ->
            for (file in review.snapshot.files) {
                checkCancelled()
                val path = file.path
                when (selected[path]) {
                    null -> continue
                    GitCommitSource.STAGED -> {
                        if (file.excluded || file.staged == null) changed()
                        review.index[path]?.let { repository.open(it.objectId, Constants.OBJ_BLOB) }
                    }
                    GitCommitSource.WORKTREE -> {
                        if (file.excluded || file.working == null) changed()
                        if (file.working == GitCommitChange.DELETE) {
                            tree.remove(path)
                            finalIndex.remove(path)
                        } else {
                            val document = worktreeFiles[path] ?: changed()
                            val bytes = (readIfWithinBlobLimit(document, path) ?: changed())
                            if (bytes.studioDigest() != file.worktreeHash) changed()
                            val type = review.checkinTypes[path]
                                ?: throw ProjectAccessException("Git 工作区文件 $path 需要运行外部内容过滤器")
                            val entry = DirCacheEntry(path).apply {
                                fileMode = review.index[path]?.fileMode ?: tree[path]?.fileMode ?: FileMode.REGULAR_FILE
                                setObjectId(inserter.insert(Constants.OBJ_BLOB, checkinBytes(bytes, type)))
                                setLength(bytes.size.toLong())
                                setLastModified(Instant.EPOCH)
                            }
                            tree[path] = entry
                            finalIndex[path] = entry
                        }
                    }
                }
            }
            inserter.flush()
        }
        writeIndex(repository, tree)
        val commit = Git.wrap(repository).commit().setMessage(message).setAuthor(identity).setCommitter(identity).call()
        if (GitCommitSource.WORKTREE in selected.values) {
            writeIndex(repository, finalIndex)
        }
        val files = review.snapshot.files
        return ProjectGitCommitResult(commit.name, selected.keys.sorted(), files.filter { it.excluded }.map { it.path },
            files.filter { !it.excluded && it.path !in selected }.map { it.path })
    }

    private fun writeIndex(repository: Repository, entries: Map<String, DirCacheEntry>) {
        val dirCache = repository.lockDirCache()
        try {
            val builder = dirCache.builder()
            for (entry in entries.values) builder.add(entry)
            if (!builder.commit()) throw ProjectAccessException("无法写入 Git 索引")
        } catch (error: DirCacheNameConflictException) {
            throw ProjectAccessException(
                "Git 索引中存在同名冲突的路径 ${error.path1} 与 ${error.path2}，无法安全提交；请先在外部 Git 客户端中解决该冲突",
                error,
            )
        } finally {
            dirCache.unlock()
        }
    }

    /**
     * Refuses a commit whose index and HEAD disagree on the type of a path. TreeWalk enters a HEAD directory when
     * the index holds a file at the same path, so that path itself never comes back and would reach the commit
     * unchecked; the mirrored case would restore a HEAD file above index children. Either way the rebuilt index can
     * hold a blob and a subtree of one name, and no tree writer validates that, so nothing is written.
     */
    private fun requireMatchingPathTypes(repository: Repository, entries: Map<String, DirCacheEntry>) {
        val head = repository.resolve(Constants.HEAD) ?: return
        val headDirectories = mutableSetOf<String>()
        val headFiles = mutableSetOf<String>()
        TreeWalk(repository).use { walk ->
            walk.addTree(repository.parseCommit(head).tree)
            walk.setRecursive(false)
            while (walk.next()) {
                checkCancelled()
                if (walk.getFileMode(0) == FileMode.TREE) {
                    headDirectories += walk.pathString
                    walk.enterSubtree()
                } else {
                    headFiles += walk.pathString
                }
            }
        }
        for (path in entries.keys) {
            if (path in headDirectories) {
                throw ProjectAccessException(
                    "路径 $path 在 Git 索引中是文件、在 HEAD 中是目录，无法安全提交；请先在外部 Git 客户端中解决该类型变更",
                )
            }
            var ancestor = path.substringBeforeLast('/', "")
            while (ancestor.isNotEmpty()) {
                if (ancestor in headFiles) {
                    throw ProjectAccessException(
                        "路径 $ancestor 在 Git 索引中是目录、在 HEAD 中是文件，无法安全提交；请先在外部 Git 客户端中解决该类型变更",
                    )
                }
                ancestor = ancestor.substringBeforeLast('/', "")
            }
        }
    }

    /**
     * Refuses a commit whose working tree and HEAD disagree on the type of a path. IndexDiff still reports such a
     * working tree path as untracked while HEAD keeps the other type, so a protected child of a HEAD directory would
     * be restored into the rebuilt index next to the working tree blob of the same name, and a protected HEAD file
     * would be restored next to its working tree children: either way the index holds a blob and a subtree of one
     * name, and no tree writer validates that. The working tree is only fully known after the diff walked it, so this
     * runs right after it and before anything is written.
     */
    private fun requireMatchingWorkingTreePathTypes(repository: Repository) {
        val head = repository.resolve(Constants.HEAD) ?: return
        TreeWalk(repository).use { walk ->
            walk.addTree(repository.parseCommit(head).tree)
            walk.setRecursive(false)
            while (walk.next()) {
                checkCancelled()
                val path = walk.pathString
                if (walk.getFileMode(0) == FileMode.TREE) {
                    if (path in worktreeFiles) {
                        throw ProjectAccessException(
                            "路径 $path 在工作区中是文件、在 HEAD 中是目录，无法安全提交；请先在外部 Git 客户端中解决该类型变更",
                        )
                    }
                    walk.enterSubtree()
                } else if (path in worktreeDirectories) {
                    throw ProjectAccessException(
                        "路径 $path 在工作区中是目录、在 HEAD 中是文件，无法安全提交；请先在外部 Git 客户端中解决该类型变更",
                    )
                }
            }
        }
    }

    /**
     * Paths whose index entry differs from HEAD, each mapped to the HEAD entry (null when HEAD lacks the path).
     * IndexDiff reports the same difference but skips assume-unchanged and skip-worktree entries, so the two trees
     * are walked directly to keep every staged path inside the exclusion rules.
     */
    private fun stagedDifferences(repository: Repository, index: DirCache, entries: Map<String, DirCacheEntry>): Map<String, DirCacheEntry?> {
        val head = repository.resolve(Constants.HEAD) ?: return entries.keys.associateWith { null }
        val staged = LinkedHashMap<String, DirCacheEntry?>()
        TreeWalk(repository).use { walk ->
            walk.addTree(repository.parseCommit(head).tree)
            walk.addTree(DirCacheIterator(index))
            walk.setRecursive(true)
            walk.setFilter(TreeFilter.ANY_DIFF)
            while (walk.next()) {
                checkCancelled()
                val path = walk.pathString
                val mode = walk.getFileMode(0)
                staged[path] = if (mode == FileMode.MISSING) null else DirCacheEntry(path).apply {
                    val id = walk.getObjectId(0)
                    fileMode = mode
                    setObjectId(id)
                    setLength(repository.open(id).size)
                    setLastModified(Instant.EPOCH)
                }
            }
        }
        return staged
    }

    /** Writes the new objects before the index and the reference, so an interrupted run never points at a missing tree. */
    private fun writeBack(
        root: GitStatusEntry,
        git: GitStatusEntry,
        gitDir: File,
        staged: ProjectGitCommitResult,
        approved: GitCommitApproval,
    ) {
        // A staged-only commit leaves even index extensions and stat cache bytes untouched.
        val updateIndex = GitCommitSource.WORKTREE in approved.selected.values
        val writes = gitDir.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(gitDir).path.replace('\\', '/') }
            // Only metadata the reader recognizes goes back; JGit also drops COMMIT_EDITMSG into the snapshot.
            .filter { it != "index" || updateIndex }
            .filter { path -> COMMIT_METADATA.matches(path) && (path !in copied || originals[path]?.contentEquals(gitDir.resolve(path).readBytes()) == false) }
            .sortedWith(compareBy({ writeOrder(it) }, { it }))
            .toList()
        val files = approved.snapshot.files
        verifyFiles(root, files)
        verifyControls(root, git)
        var written = 0
        try {
            for (path in writes) {
                checkCancelled()
                val bytes = gitDir.resolve(path).readBytes()
                val control = !path.startsWith("objects/")
                // Object writes may be slow. Check again before replacing the index or moving a ref.
                if (control) {
                    if (path != "index") verifyFiles(root, files.filter { it.path in approved.selected })
                    verifyControls(root, git, path)
                }
                write(path, bytes)
                written++
                if (control) {
                    originals[path] = bytes
                    referenceOriginals.remove(path)
                }
            }
        } catch (error: Exception) {
            throw ProjectGitRepositoryUncertain(
                "Git 仓库需要人工核对：提交 ${staged.id} 的元数据只写入了 $written/${writes.size} 个文件" +
                    "（中断于 .git/${writes.getOrNull(written).orEmpty()}）。" +
                    "不要重试 git_commit，也不要清理已写入的文件；请在外部 Git 客户端中运行 git fsck 与 git status，" +
                    "核对 .git/objects、.git/index 与引用一致后再决定是否重新提交。",
                error,
            )
        }
    }

    private fun verifyFiles(root: GitStatusEntry, files: List<GitCommitFile>) {
        val directories = mutableMapOf<String, Map<String, GitStatusEntry>>()
        for (file in files) {
            if (file.excluded || file.worktreeUnavailable != null) continue
            var document: GitStatusEntry? = root
            for (segment in file.path.split('/')) document = document?.let {
                directories.getOrPut(it.id) { children(it) }[segment]
            }
            if (document?.directory == true || document?.let { stream(it, file.path).studioHash() } != file.worktreeHash)
                changed()
        }
    }

    private fun verifyControls(root: GitStatusEntry, git: GitStatusEntry, next: String? = null) {
        if (children(root)[Constants.DOT_GIT]?.id != git.id) changed()
        val directories = mutableMapOf<String, Map<String, GitStatusEntry>>()
        val paths = (CONTROL_PATHS + referencePaths).toMutableSet()
        if (next != null) {
            paths.remove(next)
            paths.add(next)
        }
        for (path in paths) {
            var document: GitStatusEntry? = git
            for (segment in path.split('/')) document = document?.let {
                val entries = directories.getOrPut(it.id) { children(it) }
                if ("$segment.lock" in entries) throw ProjectAccessException("Git 正在更新 .git/$path，请稍后重新确认")
                entries[segment]
            }
            val original = referenceOriginals[path] ?: originals[path]
            val unchanged = when {
                document == null -> original == null
                original == null -> false
                else -> stream(document, ".git/$path").studioHash() == original.studioDigest()
            }
            if (!unchanged) throw ProjectAccessException("Git 仓库在提交期间被外部修改：.git/$path，请重新确认")
        }
    }

    private fun requireIdentity(name: String, email: String): PersonIdent {
        require(name.isNotBlank() && name.length <= MAX_IDENTITY_CHARS && name.none { it.isISOControl() }) {
            "Git 提交身份未配置：请在 author_name 中提供提交者姓名（1 至 $MAX_IDENTITY_CHARS 个字符），不要猜测"
        }
        require(email.isNotBlank() && email.length <= MAX_IDENTITY_CHARS && email.none { it.isISOControl() } && '@' in email) {
            "Git 提交身份未配置：请在 author_email 中提供提交者邮箱（例如 name@example.com），不要猜测"
        }
        return PersonIdent(name.trim(), email.trim())
    }

    private fun prepareGitDirectory(git: GitStatusEntry, target: File) {
        val metadata = children(git)
        if (metadata.keys.any { it in setOf("commondir", "reftable", "config.worktree") }) {
            throw ProjectAccessException("此 Git 工作区使用当前文件提供程序无法核实的引用或共享元数据格式")
        }
        val config = Config()
        metadata["config"]?.let {
            val raw = readControlBytes(it, ".git/config")
            originals["config"] = raw
            config.fromText(raw.toString(Charsets.UTF_8).removePrefix("\uFEFF"))
        }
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
        // Reflogs are outside the metadata this app writes back, so the commit must not create .git/logs.
        safeConfig.setBoolean("core", null, "logAllRefUpdates", false)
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

    private fun recordSnapshot(gitDir: File) {
        for (file in gitDir.walkTopDown().filter { it.isFile }) {
            val path = file.relativeTo(gitDir).path.replace('\\', '/')
            copied += path
            if ((path in CONTROL_PATHS && path != "config") || path.startsWith("refs/")) originals[path] = file.readBytes()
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
        // The control check compares provider bytes retained before normalizing the snapshot copy.
        val raw = readControlBytes(document, ".git/$path")
        referenceOriginals[path] = raw
        val value = raw.toString(Charsets.UTF_8).removePrefix("\uFEFF").trim()
        if (!ObjectId.isId(value)) {
            val reference = value.removePrefix("ref: ")
            if (reference == value || !reference.startsWith("refs/") || reference.count { it == '/' } > 30 ||
                !Repository.isValidRefName(reference) || reference.split('/').any { !safeName(it) }
            ) throw ProjectAccessException(".git/$path 包含无效的 SHA-1 对象 ID 或引用")
            var referenced: GitStatusEntry? = git
            referencePaths += reference
            for (segment in reference.split('/')) referenced = referenced?.let { children(it)[segment] }
            referenced?.let { copyReference(git, it, reference, target, visited) }
        }
        val local = target.resolve(path)
        local.parentFile?.mkdirs()
        local.writeText("$value\n")
    }

    private fun readControlBytes(document: GitStatusEntry, path: String): ByteArray = stream(document, path).use {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            if (output.size() + count > 1024 * 1024) throw ProjectAccessException("Git 元数据 $path 超过读取上限")
            output.write(buffer, 0, count)
        }
        output.toByteArray()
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

    private fun treeEntries(
        documents: Map<String, GitStatusEntry>,
        prefix: String,
        ancestors: Set<String>,
    ): Array<WorkingTreeIterator.Entry> =
        documents.values.filterNot { it.name == Constants.DOT_GIT }.map { document ->
            val path = prefix + document.name
            if (document.directory) worktreeDirectories += path else worktreeFiles[path] = document
            ProviderFile(document, path, ancestors)
        }.toTypedArray()

    private fun readIfWithinBlobLimit(document: GitStatusEntry, path: String): ByteArray? {
        if ((document.size ?: 0L) > MAX_BLOB_BYTES) return null
        return stream(document, path).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > MAX_BLOB_BYTES) return null
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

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
        override fun getMode(): FileMode = if (document.directory) FileMode.TREE else FileMode.REGULAR_FILE
        override fun getLength(): Long = if (document.directory) 0 else size
        override fun getLastModifiedInstant(): Instant = Instant.EPOCH

        // Observe only the bytes already read by JGit's ordinary tracked-file comparison.
        var autoLength: Long? = null
        var rawBinary: ObjectId? = null
        var fullyObserved = false

        // JGit otherwise turns blob read failures into object ID zero and reports a modification.
        override fun openInputStream(): InputStream = propagateReadError {
            object : FilterInputStream(stream(document, path)) {
                private var observed = 0L
                private fun count(n: Int) {
                    if (autoLength != null && n > 0) {
                        observed += n
                        if (observed == autoLength) fullyObserved = true
                    }
                }
                private val witness = autoLength?.let { GitAutoPreviewWitness(it) { id -> rawBinary = id } }
                override fun read(): Int = propagateReadError {
                    super.read().also { if (it >= 0) { witness?.read(it); count(1) } }
                }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int = propagateReadError {
                    super.read(bytes, offset, length).also { if (it > 0) { witness?.read(bytes, offset, it); count(it) } }
                }
                override fun skip(count: Long): Long = propagateReadError { super.skip(count) }
            }
        }
    }

    private inner class ProviderTreeIterator : WorkingTreeIterator {
        constructor(repository: Repository, entries: Array<Entry>) : super(repository.config.get(WorkingTreeOptions.KEY)) {
            init(entries)
            initRootIterator(repository)
        }

        constructor(parent: ProviderTreeIterator, entries: Array<Entry>) : super(parent) {
            init(entries)
        }

        override fun createSubtreeIterator(reader: ObjectReader?): AbstractTreeIterator {
            if (!walksIgnoredDirectories() && isEntryIgnored && dirCacheIterator == null) return createEmptyTreeIterator()
            val entry = current() as ProviderFile
            if (entry.document.id in entry.ancestors || entry.ancestors.size >= 80) {
                throw ProjectAccessException("Git 工作区目录包含循环引用或层级过深：${entry.path}")
            }
            return ProviderTreeIterator(this, treeEntries(children(entry.document), entry.path + "/", entry.ancestors + entry.document.id))
        }

        override fun compareMetadata(entry: DirCacheEntry): MetadataDiff = when {
            entry.isAssumeValid -> MetadataDiff.EQUAL
            (entry.rawMode and FileMode.TYPE_MASK) != (entryRawMode and FileMode.TYPE_MASK) -> MetadataDiff.DIFFER_BY_METADATA
            else -> MetadataDiff.DIFFER_BY_TIMESTAMP // SAF metadata cannot be compared to the repository's stat cache.
        }

        // JGit's automatic newline detection samples only the prefix. An ordinary asset
        // with a long text header can look equal after that conversion although Git keeps
        // the whole raw blob. Use a completed observation only; partial reads prove nothing.
        override fun isModified(entry: DirCacheEntry?, forceContentCheck: Boolean, reader: ObjectReader?): Boolean {
            val file = current() as? ProviderFile
            if (file != null && entry != null && !entry.isAssumeValid && !entry.isSkipWorkTree &&
                entryFileMode != FileMode.TREE) {
                // External filters cannot be run in this provider. Report the limitation
                // for this path only; its verified index copy remains independently usable.
                if (requiresExternalFilter()) return true
                if (eolStreamType == CoreConfig.EolStreamType.AUTO_LF) file.autoLength = entryLength
            }
            val modified = super.isModified(entry, forceContentCheck, reader)
            file?.rawBinary?.let { return it != entry?.objectId }
            return modified || (file != null && (file.autoLength ?: 0L) > 0L && !file.fullyObserved)
        }

        fun requiresExternalFilter(): Boolean = super.getCleanFilterCommand() != null

        override fun getCleanFilterCommand(): String? {
            if (requiresExternalFilter()) {
                throw UncheckedIOException(ProjectAccessException("Git 工作区文件 ${entryPathString} 需要运行外部内容过滤器"))
            }
            return null
        }
    }

    private companion object {
        val CONTROL_PATHS = setOf("HEAD", "index", "config", "packed-refs", "shallow", "info/exclude", "info/attributes")
        const val MAX_MESSAGE_CHARS = 4096
        const val MAX_IDENTITY_CHARS = 100
        const val MAX_BLOB_BYTES = 16L * 1024 * 1024
        val COMMIT_METADATA = Regex("index|HEAD|refs/.+|objects/[a-f0-9]{2}/[a-f0-9]{38}")
        val LOOSE_DIRECTORY = Regex("[a-f0-9]{2}")
        val LOOSE_NAME = Regex("[a-f0-9]{38}")
        val PACK_NAME = Regex("pack-[a-f0-9]{40}\\.(pack|idx)")

        fun writeOrder(path: String): Int = when {
            path.startsWith("objects/") -> 0
            path == "index" -> 1
            else -> 2
        }

        fun safeName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." &&
            '/' !in name && '\\' !in name && ':' !in name && '\u0000' !in name

        inline fun <T> propagateReadError(block: () -> T): T = try {
            block()
        } catch (error: IOException) {
            throw UncheckedIOException(error)
        }
    }
}
