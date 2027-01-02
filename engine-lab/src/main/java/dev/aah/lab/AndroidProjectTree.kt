package dev.aah.lab

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.util.concurrent.CancellationException

internal data class ProjectFile(val path: String, val size: Long?, val directory: Boolean = false)
internal data class ProjectFilePage(val files: List<ProjectFile>, val after: String? = null)

internal data class ProjectFileChange(val path: String, val before: String?, val after: String) {
    val summary: String
        get() {
            if (before == after) return "$path · 内容未变"
            val previousLines = before?.lines().orEmpty()
            val updatedLines = after.lines()
            val commonLength = minOf(previousLines.size, updatedLines.size)
            var start = 0
            while (start < commonLength && previousLines[start] == updatedLines[start]) start++
            var suffix = 0
            while (suffix < commonLength - start &&
                previousLines[previousLines.lastIndex - suffix] == updatedLines[updatedLines.lastIndex - suffix]
            ) suffix++
            if (previousLines.size == start && updatedLines.size == start) return "$path · 已更新换行格式"
            return buildString {
                append(path).append(" · 第 ").append(start + 1).append(" 行")
                val previousEnd = previousLines.size - suffix
                val updatedEnd = updatedLines.size - suffix
                val offset = if (previousEnd == start + 1 && updatedEnd == start + 1 &&
                    maxOf(previousLines[start].length, updatedLines[start].length) > 160
                ) {
                    (previousLines[start].commonPrefixWith(updatedLines[start]).length - 40).coerceAtLeast(0)
                } else 0
                appendChangedLines(previousLines, start, previousEnd, "-", offset)
                appendChangedLines(updatedLines, start, updatedEnd, "+", offset)
            }
        }

    private fun StringBuilder.appendChangedLines(lines: List<String>, start: Int, end: Int, prefix: String, offset: Int) {
        for (index in start until minOf(end, start + 3)) {
            val line = lines[index]
            append('\n').append(prefix).append(' ')
            if (offset > 0) append('…')
            append(line, offset, minOf(line.length, offset + 160))
            if (line.length > offset + 160) append('…')
        }
        if (end - start > 3) append('\n').append(prefix).append(" …")
    }
}

internal class ProjectBuildSnapshot(val root: File) : AutoCloseable {
    override fun close() {
        // Git objects are written read-only, and Windows refuses to delete a read-only file.
        root.walkTopDown().forEach { it.setWritable(true) }
        if (root.exists() && !root.deleteRecursively()) throw IOException("无法删除临时构建目录")
    }
}

internal open class ProjectAccessException(message: String, cause: Throwable? = null) : IOException(message, cause)
private class ProjectFileLimitException(path: String) : ProjectAccessException("$path 超过项目文件读取上限")
private class ProjectMutationUncertain(message: String, cause: Throwable) : ProjectAccessException(message, cause)

/** Reads Android project files through the directory selected with ACTION_OPEN_DOCUMENT_TREE. */
internal class AndroidProjectTree @JvmOverloads constructor(context: Context, val uri: Uri, private val changes: ProjectChangeJournal.Edit? = null) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    val journalKey = ProjectChangeJournal.projectKey(uri)

    init {
        require(changes == null || changes.project == journalKey)
    }

    private var modules: Set<String> = setOf("app")
    private val treeId = DocumentsContract.getTreeDocumentId(uri)
    private val isDocumentInTree = uri.pathSegments.getOrNull(2) == "document"
    private val grantUri = if (isDocumentInTree) DocumentsContract.buildTreeDocumentUri(checkNotNull(uri.authority), treeId) else uri
    private val rootId = if (isDocumentInTree) DocumentsContract.getDocumentId(uri) else treeId

    fun checkAccess() {
        access(refreshModules = false) { requireRootDirectory() }
    }

    /** A child project has its own document URI, but inherits the parent's persisted tree grant. */
    fun compilationScope(generation: String?): String? = access(write = generation != null, refreshModules = false) {
        val grant = resolver.persistedUriPermissions.singleOrNull { it.uri == grantUri } ?: return@access null
        if (!grant.isReadPermission || grant.persistedTime < 0L) return@access null
        if (generation != null && (!grant.isWritePermission ||
                generation.substringAfterLast('@').toLongOrNull() != grant.persistedTime)) return@access null
        studioDigest("${uri}\n${grant.persistedTime}\n${generation.orEmpty()}")
    }

    fun checkWorkspaceAccess() = access(write = true, refreshModules = false) {
        requireWorkspaceDirectory()
    }

    @JvmOverloads fun createChildProject(
        directoryName: String,
        applicationId: String,
        appName: String,
        changesForChild: ((Uri) -> ProjectChangeJournal.Edit)? = null,
    ): Pair<AndroidProjectTree, String> =
        access(write = true, refreshModules = false) {
            require(validName(directoryName) && directoryName.isNotBlank()) { "请输入一个有效的直接子目录名称" }
            requireWorkspaceDirectory()
            val template = ComposeProjectTemplate(applicationId, appName)
            createDocuments { creation ->
                val directory = creation.addDirectory(rootId, directoryName)
                val childUri = documentUri(directory.id)
                val child = AndroidProjectTree(appContext, childUri, changesForChild?.invoke(childUri))
                child.writeTemplate(template, creation)
                child to template.summary
            }
        }

    fun copyVersion(directoryName: String, files: Map<String, String>) =
        access(write = true, refreshModules = false) {
            require(validName(directoryName) && directoryName.isNotBlank() && files.isNotEmpty())
            requireWorkspaceDirectory()
            createDocuments { creation ->
                val directory = creation.addDirectory(rootId, directoryName)
                val child = AndroidProjectTree(appContext, documentUri(directory.id))
                val parents = mutableMapOf<String, String>()
                for ((path, content) in files) {
                    require(isValidPath(path) && ProjectRepositoryContext.allowsFile(path))
                    var parent = directory.id
                    var prefix = ""
                    for (part in path.split('/').dropLast(1)) {
                        prefix += "$part/"
                        parent = parents.getOrPut(prefix) { creation.addDirectory(parent, part, onlyNewSiblings = true).id }
                    }
                    creation.addFile(child, parent, path, content, textBytes(content, path), onlyNewSiblings = true)
                }
                child
            }
        }

    fun restoreVersion(files: Map<String, String>, expected: Map<String, String>) = access(write = true) {
        val current = createBuildSnapshot().use { SourceInput.read(it.root, emptyList()) }
        val conflict = versionConflicts(expected, current.stamps) + current.omitted
        check(conflict.isEmpty()) { "工程已变化 · " + conflict.take(6).joinToString() }
        val remaining = restoreRemovals(current.text, files)
        check(remaining.isEmpty()) { "恢复需要移除文件，请改用副本 · " + remaining.take(6).joinToString() }
        val changed = files.filter { (path, text) -> current.text[path] != text }
        changed.keys.forEach(::requireFilePath)
        changed.forEach { (path, content) ->
            check(fileStamp(path) == expected[path]) { "恢复时文件发生变化 · $path" }
            writeFile(path, content)
        }
        changed.size
    }

    fun initializeProject(applicationId: String, appName: String): String = access(write = true, refreshModules = false) {
        val template = ComposeProjectTemplate(applicationId, appName)
        createDocuments { writeTemplate(template, it) }
        template.summary
    }

    private fun writeTemplate(template: ComposeProjectTemplate, creation: ProjectCreation) {
        requireRootDirectory()
        if (children(rootId).isNotEmpty()) throw ProjectAccessException("初始化工程需要空目录，请选择另一个目录")
        val files = template.files.map { (path, content) ->
            requireFilePath(path)
            Triple(path, content, textBytes(content, path))
        }
        val directories = mutableMapOf<String, String>()
        for ((path, content, bytes) in files) {
            var parentId = rootId
            var parentPath = ""
            val parts = path.split('/')
            for (directory in parts.dropLast(1)) {
                parentPath = if (parentPath.isEmpty()) directory else "$parentPath/$directory"
                parentId = directories.getOrPut(parentPath) {
                    creation.addDirectory(parentId, directory, this, parentPath, onlyNewSiblings = true).id
                }
            }
            creation.addFile(this, parentId, path, content, bytes, onlyNewSiblings = true)
        }
    }

    fun createProjectDirectory(path: String): String = access(write = true) {
        requirePath(path)
        require(ProjectRepositoryContext.allowsDirectory(path)) { "此目录受保护，无法创建 $path" }
        val scoped = scopedPath(path)
        require(scoped == "app/src" || scoped == "app/src/main" || scoped == "app/src/test" ||
            scoped.startsWith("app/src/main/") || scoped.startsWith("app/src/test/")) {
            "请在现有模块的 src/main 或 src/test 内创建目录"
        }
        val parts = path.split('/')
        val module = child(rootId, parts.first())?.takeIf { it.directory }
            ?: throw ProjectAccessException("找不到模块目录 ${parts.first()}")
        createDocuments { creation ->
            var parent = module.id
            for (index in 1..parts.lastIndex) {
                val name = parts[index]
                val existing = child(parent, name)
                if (existing != null && (index == parts.lastIndex || !existing.directory)) {
                    throw ProjectAccessException("已存在 ${parts.take(index + 1).joinToString("/")}")
                }
                parent = (existing ?: creation.addDirectory(parent, name, this, parts.take(index + 1).joinToString("/"))).id
            }
        }
        "已创建目录 $path"
    }

    private fun requireRootDirectory(): Entry = findDocument(rootId)?.takeIf { it.directory }
        ?: throw ProjectAccessException("所选目录已移动或删除，请重新选择")

    private fun requireWorkspaceDirectory() {
        if (requireRootDirectory().flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0) {
            throw ProjectAccessException("无法在所选工作区创建工程目录")
        }
    }

    fun listFiles(path: String = ""): List<ProjectFile> = access {
        if (path.isNotEmpty()) requirePath(path)
        val document = if (path.isEmpty()) {
            findDocument(rootId) ?: throw ProjectAccessException("所选项目目录已移动或删除，请重新选择")
        } else requireDocument(path)
        val files = mutableListOf<ProjectFile>()
        walk(path, document) { relative, file ->
            if (!file.directory) files += ProjectFile(relative, file.size)
        }
        files.sortedBy(ProjectFile::path)
    }

    fun deliveryText(path: String) = access {
        require(ProjectRepositoryContext.allowsFile(path)) { "不能交付受保护的文件" }
        readText(repositoryFile(path), path)
    }

    fun fileStamp(path: String): String? = access {
        requireFilePath(path)
        resolve(path)?.let { studioDigest(readText(it, path)) }
    }

    fun readFile(path: String): String = access {
        requireFilePath(path)
        readText(requireDocument(path), path)
    }

    fun readScriptInput(path: String): String = access {
        requireFilePath(path)
        val file = requireDocument(path)
        // Bound the actual stream, not potentially stale SAF metadata. Never run on a prefix.
        try {
            readText(file, path, PROJECT_SCRIPT_INPUT_BYTES.toLong())
        } catch (oversized: ProjectFileLimitException) {
            throw IllegalArgumentException(PROJECT_SCRIPT_INPUT_TOO_LARGE, oversized)
        }
    }

    fun listRepositoryFiles(directory: String, after: String, glob: String = ""): ProjectFilePage =
        listRepositoryPages(directory, ProjectFilePage(emptyList(), after), recursive = true, glob = glob)

    // Only the interactive Files screen may opt into ZIP or media metadata. Model tools continue using
    // listRepositoryFiles/searchRepository and never request this view.
    @JvmOverloads
    fun browseRepository(
        directory: String, after: String, includeArchives: Boolean = false, includeMedia: Boolean = false,
    ): ProjectFilePage = listRepositoryPages(directory, ProjectFilePage(emptyList(), after),
        includeArchives = includeArchives, includeMedia = includeMedia)

    fun browseRepositoryPages(directory: String, count: Int, current: ProjectFilePage): ProjectFilePage =
        listRepositoryPages(directory, current, count, includeArchives = true, includeMedia = true)

    fun openProjectArchive(path: String): StudioArchivePreview =
        StudioArchivePreview.openProjectSnapshot(path, appContext.cacheDir) { output ->
            val bytes = access(refreshModules = false) {
                if (!path.isStudioArchivePreview() || !isValidPath(path) || !ProjectRepositoryContext.allowsDirectory(path)) {
                    throw StudioArchivePreviewException("请选择当前工程中可读取的 ZIP 文件")
                }
                val file = resolve(path, bounded = false)?.takeUnless { it.directory }
                    ?: throw StudioArchivePreviewException("找不到选中的 ZIP 文件")
                try {
                    copyFile(file, path, STUDIO_ARCHIVE_SOURCE_BYTES, output)
                } catch (_: ProjectFileLimitException) {
                    throw StudioArchivePreviewException("ZIP 文件不能超过 4 MiB")
                }
            }
            // The copy may take time even though its size is bounded. Don't open or return
            // the preview if permission was lost while the content provider was reading it.
            access(refreshModules = false) { bytes }
        }

    fun openProjectMedia(path: String): StudioLocalMedia =
        StudioLocalMedia.openProjectSnapshot(path, appContext.cacheDir) { output ->
            val bytes = access(refreshModules = false) {
                if (!path.isStudioMediaPreview() || !isValidPath(path) || !ProjectRepositoryContext.allowsDirectory(path)) {
                    throw StudioLocalMediaException("请选择当前工程中可读取的音视频文件")
                }
                val file = resolve(path, bounded = false)?.takeUnless { it.directory }
                    ?: throw StudioLocalMediaException("找不到选中的音视频文件")
                try {
                    copyFile(file, path, STUDIO_LOCAL_MEDIA_MAX_BYTES, output)
                } catch (_: ProjectFileLimitException) {
                    throw StudioLocalMediaException("媒体文件不能超过 48 MiB")
                }
            }
            access(refreshModules = false) { bytes }
        }

    private fun listRepositoryPages(
        directory: String,
        current: ProjectFilePage,
        count: Int = 1,
        recursive: Boolean = false,
        glob: String = "",
        includeArchives: Boolean = false,
        includeMedia: Boolean = false,
    ): ProjectFilePage {
        if (count <= 0) return current
        return access(refreshModules = false) {
            val matchesFilename = projectFilenameGlob(glob)
            val root = repositoryDirectory(directory)
            readProjectDirectoryPages(count, current, limit = if (recursive) 192 else 96, entries = { after ->
                if (after.isNotEmpty()) requireRepositoryAfter(directory, after)
                repositoryEntries(directory, root, after, recursive = recursive,
                    includeArchives = includeArchives, includeMedia = includeMedia)
            }, onNextPage = { checkProjectAccess(write = false) }) { path, file ->
                if (matchesFilename(path) &&
                    (file.directory || isInteractiveBinary(path, includeArchives, includeMedia) || isRepositoryText(file, path))) {
                    ProjectFile(path, file.size, file.directory)
                } else null
            }
        }
    }

    fun searchRepository(
        query: String,
        directory: String,
        after: ProjectSearchCursor?,
        regex: Boolean = false,
        glob: String = "",
    ): ProjectSearchPage =
        access(refreshModules = false) {
            val search = ProjectTextSearch(query, regex)
            val matchesFilename = projectFilenameGlob(glob)
            val root = repositoryDirectory(directory)
            if (after != null) requireRepositoryAfter(directory, after.path)
            var scanned = 0
            for ((path, file) in repositoryEntries(directory, root, after?.path.orEmpty(), includeAfter = true)) {
                if (search.full || scanned == 192) {
                    return@access ProjectSearchPage(search.matches, ProjectSearchCursor(path, ProjectTextPosition()), search.skippedLongLines)
                }
                scanned++
                if (!matchesFilename(path)) continue
                val cursor = ProjectTextReader(openFile(file, path)).use { reader ->
                    search.scan(path, reader, after?.takeIf { it.path == path })
                }
                if (cursor != null) return@access ProjectSearchPage(search.matches, cursor, search.skippedLongLines)
            }
            ProjectSearchPage(search.matches, null, search.skippedLongLines)
        }

    fun readRepositoryPage(path: String, first: ProjectTextPosition, maxChars: Int, maxLines: Int): ProjectTextPage =
        access(refreshModules = false) {
            readRepositoryPage(repositoryFile(path), path, first, maxChars, maxLines)
        }

    fun rootInstructions(): ProjectTextPage? = access(refreshModules = false) {
        val path = "AGENTS.md"
        val file = child(requireRootDirectory().id, path, bounded = false) ?: return@access null
        if (file.directory) throw ProjectAccessException("$path 应为 UTF-8 文本文件")
        readRepositoryPage(file, path, ProjectTextPosition(), 4096, 160)
    }

    fun checkSkillImport(skill: StudioSkillImport) = access(write = true, refreshModules = false) {
        requireRootDirectory()
        // Undo preserves shared skill directories, but initialization requires a completely empty root.
        val emptyRoot = scanChildren(rootId) { !it.moveToNext() }
        if (emptyRoot) throw ProjectAccessException("当前目录为空，请先初始化工程再导入技能")
        require(validStudioSkillName(skill.name) && isValidPath(skill.path) && ProjectRepositoryContext.allowsFile(skill.path))
        for (root in projectSkillRoots) {
            val folder = "$root/skills/" + skill.name
            if (resolve(folder) != null) throw ProjectAccessException("已存在 $folder，本次不会覆盖。请先检查工程中的同名技能。")
        }
    }

    /** UI-only, create-only operation. General file tools keep their existing scope. */
    fun importStudioSkill(skill: StudioSkillImport) = access(write = true, refreshModules = false) {
        checkNotNull(changes) { "导入技能需要工程更改记录" }
        checkSkillImport(skill) // Repeat under the write lock; the preview is not a reservation.
        createDocuments { creation ->
            // Roll back shared parents on failure, but never own them on undo: other skills can use them.
            val agents = child(rootId, ".agents") ?: creation.addDirectory(rootId, ".agents")
            val skills = child(agents.id, "skills") ?: creation.addDirectory(agents.id, "skills")
            val folder = creation.addDirectory(skills.id, skill.name, this, skill.path.substringBeforeLast('/'))
            creation.addFile(this, folder.id, skill.path, skill.content, textBytes(skill.content, skill.path),
                onlyNewSiblings = true)
            check(readStudioSkill(skill.name, ProjectTextPosition()).first == skill.path) {
                "工程中的同名技能已变化，已中止导入"
            }
        }
    }

    fun listStudioSkills(after: String?): StudioSkillCatalog = access(refreshModules = false) {
        require(after == null || validStudioSkillName(after)) { "技能续页位置无效" }
        val candidates = sortedMapOf<String, MutableList<Pair<String, Entry>>>()
        for ((prefix, directory) in studioSkillDirectories()) {
            val names = mutableSetOf<String>()
            for (candidate in children(directory.id)) {
                val name = candidate.name
                if (!candidate.directory || !validStudioSkillName(name) || after != null && name <= after) continue
                if (!names.add(name)) throw ProjectAccessException("技能目录存在重名项目 $prefix/skills/$name")
                candidates.getOrPut(name, ::mutableListOf).add(prefix to candidate)
            }
        }
        var scanned = 0
        var skipped = 0
        var last: String? = null
        val skills = mutableListOf<StudioSkill>()
        for ((name, options) in candidates) {
            if (scanned == 20) return@access StudioSkillCatalog(skills, last, skipped)
            scanned++
            last = name
            val skill = findStudioSkill(name, options)
            if (skill == null) skipped++ else skills += skill.first
        }
        StudioSkillCatalog(skills, null, skipped)
    }

    fun readStudioSkill(name: String, first: ProjectTextPosition): Pair<String, ProjectTextPage> = access(refreshModules = false) {
        require(validStudioSkillName(name)) { "请输入有效的技能名称" }
        require(first.line >= 1 && first.column >= 1) { "技能行号和列号从 1 开始" }
        val candidates = studioSkillDirectories().mapNotNull { (prefix, directory) ->
            child(directory.id, name)?.takeIf { it.directory }?.let { prefix to it }
        }
        val (skill, entry) = findStudioSkill(name, candidates)
            ?: throw StudioExtensionToolException("找不到包含有效 SKILL.md 的技能 $name")
        val output = ByteArrayOutputStream()
        copyFile(entry, skill.path, 64 * 1024L, output)
        val page = ProjectTextReader(output.toByteArray().inputStream()).use { reader -> reader.readPage(first, 6_000, 200) }
        skill.path to page
    }

    private fun studioSkillDirectories(): List<Pair<String, Entry>> {
        val root = requireRootDirectory()
        return projectSkillRoots.mapNotNull { prefix ->
            val directory = child(root.id, prefix)?.takeIf { it.directory } ?: return@mapNotNull null
            child(directory.id, "skills")?.takeIf { it.directory }?.let { prefix to it }
        }
    }

    private fun findStudioSkill(name: String, candidates: List<Pair<String, Entry>>): Pair<StudioSkill, Entry>? {
        for ((prefix, directory) in candidates) {
            val file = child(directory.id, "SKILL.md")?.takeUnless { it.directory } ?: continue
            val path = "$prefix/skills/$name/SKILL.md"
            if (!ProjectRepositoryContext.allowsFile(path) || file.flags and Document.FLAG_VIRTUAL_DOCUMENT != 0) continue
            val header = try {
                ProjectTextReader(openFile(file, path)).use { it.readPage(ProjectTextPosition(), 4096, 80) }
            } catch (_: CharacterCodingException) {
                continue
            } catch (_: ProjectTextFormatException) {
                continue
            }
            val description = studioSkillDescription(header.content, name) ?: continue
            return StudioSkill(name, path, description) to file
        }
        return null
    }

    /** Preview-only: resolve a small number of precise references under the opened HTML's folder. */
    fun openOfflinePreviewAssets(path: String, html: String): StudioWebAssetLoad = access(refreshModules = false) {
        require(OfflinePreviewKind.fromPath(path) == OfflinePreviewKind.HTML &&
            isValidPath(path) && ProjectRepositoryContext.allowsFile(path))
        requireRootDirectory()
        val frozen = loadStudioWebAssets(path, html) { related, limit ->
            try {
                val file = resolve(related)?.takeUnless { it.directory }
                if (file == null || file.size?.let { it > limit } == true) null
                else openFile(file, related).use { it.readStudioWebAsset(limit) }
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        // Refuse to display a snapshot obtained during loss of the document grant.
        checkAccess()
        frozen
    }

    fun openEditorFile(path: String, first: ProjectTextPosition?): ProjectEditorDocument = access(refreshModules = first == null) {
        val file = repositoryFile(path)
        val fitsEditor = first == null && file.size?.let { it <= MAX_TEXT_BYTES } != false
        val writable = fitsEditor && file.flags and Document.FLAG_SUPPORTS_WRITE != 0 && hasWriteGrant() &&
            try {
                refreshProjectModules()
                inProjectScope(path) && !isProjectDir(path)
            } catch (_: IOException) {
                false
            }
        val fitsPreview = first == null && OfflinePreviewKind.fromPath(path) != null &&
            file.size?.let { it <= MAX_OFFLINE_PREVIEW_BYTES } != false
        if (writable || fitsPreview) {
            try {
                val limit = if (writable) MAX_TEXT_BYTES else MAX_OFFLINE_PREVIEW_BYTES.toLong()
                return@access ProjectEditorDocument(ProjectTextPage(readText(file, path, limit)), editable = writable)
            } catch (_: ProjectFileLimitException) {
                // A provider can omit a document's size or return an outdated size.
            }
        }
        ProjectEditorDocument(readRepositoryPage(file, path, first ?: ProjectTextPosition(), 12_000, 250))
    }

    private fun readRepositoryPage(
        file: Entry,
        path: String,
        first: ProjectTextPosition,
        maxChars: Int,
        maxLines: Int,
    ): ProjectTextPage = try {
        ProjectTextReader(openFile(file, path)).use { it.readPage(first, maxChars, maxLines) }
    } catch (error: CharacterCodingException) {
        throw ProjectAccessException("$path 须为 UTF-8 文本", error)
    } catch (error: ProjectTextFormatException) {
        throw ProjectAccessException("$path 须为 UTF-8 文本", error)
    }

    private fun isRepositoryText(file: Entry, path: String): Boolean = try {
        ProjectTextReader(openFile(file, path)).use { it.readPage(ProjectTextPosition(), 4096, 4096) }
        true
    } catch (_: CharacterCodingException) {
        false
    } catch (_: ProjectTextFormatException) {
        false
    }

    private fun repositoryDirectory(path: String): Entry {
        require(path.isEmpty() || isValidPath(path) && ProjectRepositoryContext.allowsDirectory(path)) {
            "请使用选定工程内可读取的目录路径"
        }
        if (path.isEmpty()) return requireRootDirectory()
        return resolve(path, bounded = false)?.takeIf { it.directory }
            ?: throw ProjectAccessException("找不到目录 $path")
    }

    private fun repositoryFile(path: String): Entry {
        require(isValidPath(path) && ProjectRepositoryContext.allowsFile(path)) { "请使用选定工程内可读取的文件路径" }
        return resolve(path, bounded = false)?.takeUnless { it.directory }
            ?: throw ProjectAccessException("找不到文件 $path")
    }

    private fun requireRepositoryAfter(directory: String, path: String) {
        require(isValidPath(path) && ProjectRepositoryContext.allowsDirectory(path) &&
            (directory.isEmpty() || path.startsWith("$directory/"))) { "续页位置无效" }
    }

    private fun repositoryEntries(
        directory: String,
        root: Entry,
        after: String,
        includeAfter: Boolean = false,
        recursive: Boolean = true,
        includeArchives: Boolean = false,
        includeMedia: Boolean = false,
    ) =
        sequence<Pair<String, Entry>> {
            val ancestors = mutableSetOf<String>()
            suspend fun SequenceScope<Pair<String, Entry>>.visit(path: String, entry: Entry) {
                if (!ancestors.add(entry.id)) throw ProjectAccessException("项目目录包含循环引用 $path")
                val prefix = if (path.isEmpty()) "" else "$path/"
                val names = mutableSetOf<String>()
                val children = children(entry.id, bounded = false)
                for (child in children.sortedBy { if (recursive && it.directory) "${it.name}/" else it.name }) {
                    checkInterrupted()
                    val relative = prefix + child.name
                    val binaryPreview = isInteractiveBinary(relative, includeArchives, includeMedia)
                    // Known media extensions would otherwise enter the text scanner. Keep fresh
                    // preview targets on the explicit UI-only binary path.
                    val allowed = when {
                        child.directory || binaryPreview -> ProjectRepositoryContext.allowsDirectory(relative)
                        relative.isStudioMediaPreview() -> false
                        else -> ProjectRepositoryContext.allowsFile(relative)
                    }
                    if (!allowed || child.flags and Document.FLAG_VIRTUAL_DOCUMENT != 0) continue
                    require(validName(child.name) && isValidPath(relative)) { "项目中包含无效文件路径 $relative" }
                    if (!names.add(child.name)) throw ProjectAccessException("目录存在重名项目 $relative")
                    if (recursive && child.directory) {
                        val descendantPrefix = "$relative/"
                        if (after < descendantPrefix || after.startsWith(descendantPrefix)) visit(relative, child)
                    } else if (relative > after || includeAfter && relative == after) {
                        yield(relative to child)
                    }
                }
                ancestors.remove(entry.id)
            }
            visit(directory, root)
        }

    private fun isInteractiveBinary(path: String, includeArchives: Boolean, includeMedia: Boolean) =
        includeArchives && path.isStudioArchivePreview() || includeMedia && path.isStudioMediaPreview()

    fun writeFile(path: String, content: String, protectFileClearing: Boolean = false): ProjectFileChange =
        writeFile(path, content, createOnly = false, protectFileClearing = protectFileClearing)

    fun createFile(path: String, content: String): ProjectFileChange = writeFile(path, content, createOnly = true)

    private fun writeFile(path: String, content: String, createOnly: Boolean, protectFileClearing: Boolean = false): ProjectFileChange = access(write = true) {
        requireFilePath(path)
        val bytes = textBytes(content, path)
        val existing = resolve(path)
        if (createOnly && existing != null) throw ProjectAccessException("此文件已存在 $path")
        val before = existing?.let { readText(it, path) }
        if (protectFileClearing) checkFileClearing(path, before, content)
        save(path, existing, before, content, bytes)
    }

    fun replaceInFile(path: String, oldText: String, newText: String, protectFileClearing: Boolean = false): ProjectFileChange = access(write = true) {
        requireFilePath(path)
        require(oldText.isNotEmpty()) { "请提供要替换的原文" }
        val file = requireDocument(path)
        val before = readText(file, path)
        val offset = uniqueProjectMatch(path, before, oldText)
        val after = before.replaceRange(offset, offset + oldText.length, newText)
        if (protectFileClearing) checkFileClearing(path, before, after)
        save(path, file, before, after, textBytes(after, path))
    }

    fun applyProjectPatch(edits: List<ProjectPatchEdit>, protectFileClearing: Boolean): ProjectPatchResult = access(write = true) {
        val journal = checkNotNull(changes) { "多文件补丁需要项目任务的更改记录" }
        require(edits.size in 1..20) { "每个多文件补丁须包含 1 至 20 个文件" }
        require(edits.all { it.path.length in 1..1024 } && edits.sumOf { it.path.length } <= 4096) { "补丁路径过长" }
        require(edits.distinctBy(ProjectPatchEdit::path).size == edits.size) { "每个补丁文件路径只能出现一次" }

        val files = mutableSetOf<String>()
        val creations = mutableSetOf<Pair<String, String>>()
        var checkedPath: String? = null
        val planned = try {
            val prepared = edits.map { edit ->
                checkedPath = edit.path
                val plan = preparePatchEdit(edit, protectFileClearing)
                val unique = if (plan.file != null) files.add(plan.file.id)
                    else creations.add(requireNotNull(plan.parentId) to edit.path.substringAfterLast('/'))
                if (!unique) throw ProjectChangeConflict(edit.path, "不同的补丁路径指向同一文档：${edit.path}")
                plan
            }
            checkedPath = null
            journal.preflight(prepared.associate { it.edit.path to it.before }, journalTarget)
            prepared
        } catch (error: Exception) {
            val failure = patchFailure(error, checkedPath)
            return@access ProjectPatchResult(failure = failure, remaining = edits.map { it.path }.filter { it != failure.path })
        }

        val changed = mutableListOf<String>()
        val unchanged = mutableListOf<String>()
        for ((index, plan) in planned.withIndex()) {
            val (path, expected, content) = plan.edit
            try {
                checkInterrupted()
                if (expected == content) {
                    if (journalTarget.image(path) != plan.before) {
                        throw ProjectChangeConflict(path, "补丁预检后文件已更改：$path")
                    }
                    unchanged += path
                } else {
                    if (plan.file != null) {
                        save(path, plan.file, expected, content, plan.bytes)
                    } else {
                        val parent = resolve(path.substringBeforeLast('/', ""))
                        if (parent == null || parent.id != plan.parentId) {
                            throw ProjectChangeConflict(path, "补丁预检后父目录已更改：$path")
                        }
                        createDocuments { it.addFile(this, parent.id, path, content, plan.bytes) }
                    }
                    changed += path
                }
            } catch (error: Exception) {
                if (error is CancellationException || error is ToolApprovalDenied) throw error
                val mayHaveChanged = when (error) {
                    is ProjectChangeConflict -> false
                    is ProjectMutationUncertain -> true
                    else -> try {
                        plan.before != journalTarget.image(path)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        true
                    }
                }
                val failure = patchFailure(error, path, mayHaveChanged)
                return@access ProjectPatchResult(changed, unchanged, failure, edits.drop(index + 1).map(ProjectPatchEdit::path))
            }
        }
        ProjectPatchResult(changed, unchanged)
    }

    private data class PreparedPatchEdit(
        val edit: ProjectPatchEdit,
        val file: Entry?,
        val parentId: String?,
        val bytes: ByteArray,
    ) {
        val before get() = file?.let { ProjectChangeJournal.Image(it.id, edit.expected) }
    }

    private fun preparePatchEdit(edit: ProjectPatchEdit, protectFileClearing: Boolean): PreparedPatchEdit {
        val (path, expected, content) = edit
        requireFilePath(path)
        require(ProjectRepositoryContext.allowsFile(path)) { "补丁仅支持可读取的项目文本文件：$path" }
        val bytes = patchTextBytes(content, path)
        expected?.let { patchTextBytes(it, path) }
        val file = resolve(path)
        if (file?.directory == true || (file == null) != (expected == null) ||
            file != null && readText(file, path) != expected) {
            throw ProjectChangeConflict(path, "补丁预期原文与当前文件不符：$path")
        }
        if (protectFileClearing) checkFileClearing(path, expected, content)
        val parentId = if (file != null) {
            if (expected != content) requireWritable(file, path)
            null
        } else {
            val parent = resolve(path.substringBeforeLast('/', "")) ?: throw ProjectAccessException("补丁的父目录不存在：$path")
            requireCreatableDirectory(parent, path.substringAfterLast('/'))
            parent.id
        }
        return PreparedPatchEdit(edit, file, parentId, bytes)
    }

    private fun patchFailure(error: Exception, path: String?, mayHaveChanged: Boolean = false): ProjectPatchFailure {
        if (error is CancellationException || error is ToolApprovalDenied) throw error
        val conflict = error as? ProjectChangeConflict
        val message = if (error is SecurityException) "项目目录授权已失效或权限不足，请重新选择目录"
            else error.message ?: "补丁操作失败"
        return ProjectPatchFailure(conflict?.path ?: path, message, conflict != null, mayHaveChanged)
    }

    fun undoChanges(journal: ProjectChangeJournal, taskId: String): ProjectChangeJournal.UndoResult =
        access(write = true, refreshModules = false) {
            requireRootDirectory()
            journal.undo(journalKey, taskId, journalTarget)
        }

    private val journalTarget = object : ProjectChangeJournal.Target {
        override fun image(path: String): ProjectChangeJournal.Image? = journalEntry(path)?.let { journalImage(it, path) }

        override fun childNames(path: String): List<String> = children(requireNotNull(journalEntry(path)).id).map(Entry::name)

        override fun restore(path: String, expected: ProjectChangeJournal.Image, original: ProjectChangeJournal.Image?) {
            val entry = journalEntry(path)
            if (entry == null || journalImage(entry, path) != expected) {
                throw ProjectAccessException("文件在撤销期间发生变化")
            }
            if (original == null) {
                if (entry.directory && children(entry.id).isNotEmpty()) {
                    throw ProjectAccessException("目录在撤销期间出现了新内容")
                }
                delete(entry)
                if (journalEntry(path) != null) throw ProjectAccessException("无法确认项目已删除")
            } else {
                requireWritable(entry, path)
                writeVerified(entry, path, textBytes(requireNotNull(original.text), path))
            }
        }
    }

    private fun journalEntry(path: String): Entry? {
        // Recorded paths were validated when edited. Restoring settings can change which modules are declared.
        val parts = path.split('/')
        require(path.length <= 1024 && parts.size <= 40 && parts.all(::validName)) { "项目更改路径无效 $path" }
        return resolve(path)
    }

    private fun journalImage(entry: Entry, path: String) =
        ProjectChangeJournal.Image(entry.id, if (entry.directory) null else readText(entry, path))

    fun hasGradleWrapper(): Boolean = access(refreshModules = false) {
        resolve("gradle/wrapper/gradle-wrapper.properties")?.directory == false
    }

    fun hasAppModule(): Boolean = access(refreshModules = false) {
        child(rootId, "app", bounded = false)?.directory == true
    }

    fun canCreateAppFiles(): Boolean = hasWriteGrant() && hasAppModule()

    fun gitStatus(includeIgnored: Boolean = false): String = readGit { git, root -> git.read(root, includeIgnored) }

    fun gitDiff(staged: Boolean, path: String, offset: Int): ProjectGitDiffPage = readGit { git, root ->
        require(path.isEmpty() || isValidPath(path) && ProjectRepositoryContext.allowsDirectory(path)) {
            "请使用选定工程内可读取的 Git 路径"
        }
        git.diff(root, staged, path, offset)
    }

    fun gitLog(limit: Int, offset: Int): ProjectGitLogPage = readGit { git, root -> git.log(root, limit, offset) }

    fun gitCommitPlan(request: GitCommitRequest): GitCommitPlan =
        withGitWrite { git, root -> git.plan(root, request) }

    fun gitCommit(request: GitCommitRequest, approved: GitCommitApproval): ProjectGitCommitResult =
        withGitWrite { git, root -> git.commit(root, request, approved) }

    private fun <T> withGitWrite(action: (ProjectGitWrite, GitStatusEntry) -> T): T =
        access(write = true, refreshModules = false) {
            fun Entry.gitEntry() = GitStatusEntry(id, name, directory, size)
            val directory = requireGitDirectory()
            val git = ProjectGitWrite(
                cacheDirectory = appContext.cacheDir,
                repositoryKey = journalKey,
                list = { directory -> children(directory.id).map { it.gitEntry() } },
                open = { file ->
                    resolver.openInputStream(documentUri(file.id))
                        ?: throw ProjectAccessException("无法读取 Git 工作区文件 ${file.name}")
                },
                write = { path, bytes ->
                    if (requireGitDirectory().id != directory.id) throw ProjectAccessException("Git 仓库已变更")
                    writeGitMetadata(directory, path, bytes)
                },
                checkCancelled = ::checkInterrupted,
            )
            action(git, requireRootDirectory().gitEntry())
        }

    private fun requireGitDirectory(): Entry = child(rootId, ".git")?.takeIf { it.directory }
        ?: throw ProjectAccessException("所选目录中没有可读取的 .git 目录")

    fun gitPushPlan(): GitPushPlan = withGitPush { git, root, account -> git.plan(root, account) }

    fun gitPush(approved: GitPushPlan): ProjectGitPushResult =
        withGitPush { git, root, account -> git.push(root, account, approved) }

    private fun <T> withGitPush(
        action: (ProjectGitPush, GitStatusEntry, GitCredential?) -> T,
    ): T = access(refreshModules = false) {
        fun Entry.gitEntry() = GitStatusEntry(id, name, directory, size)
        val git = ProjectGitPush(
            cacheDirectory = appContext.cacheDir,
            list = { directory -> children(directory.id).map { it.gitEntry() } },
            open = { file ->
                resolver.openInputStream(documentUri(file.id))
                    ?: throw ProjectAccessException("无法读取 Git 工作区文件 ${file.name}")
            },
            checkCancelled = ::checkInterrupted,
        )
        val credential = ProjectGitCredentials(appContext).load()
        try {
            action(git, requireRootDirectory().gitEntry(), credential)
        } finally {
            credential?.token?.fill(Char(0))
        }
    }

    /** Git metadata is outside the project file scope and the change journal; only a commit may write it. */
    private fun writeGitMetadata(git: Entry, path: String, bytes: ByteArray) {
        val parts = path.split('/')
        var parent = git
        for (name in parts.dropLast(1)) {
            val existing = child(parent.id, name)
            parent = if (existing != null) {
                if (!existing.directory) throw ProjectAccessException(".git/$path 的上级 $name 应为目录")
                existing
            } else {
                requireCreatableDirectory(parent, name)
                val id = createDocument(parent.id, name, Document.MIME_TYPE_DIR)
                child(parent.id, name)?.takeIf { it.id == id && it.directory }
                    ?: throw ProjectAccessException("文档提供程序无法按原名称新建 .git/$name")
            }
        }
        val name = parts.last()
        val existing = child(parent.id, name)
        if (existing != null) {
            if (existing.directory) throw ProjectAccessException(".git/$path 应为文件")
            requireWritable(existing, ".git/$path")
            writeVerified(existing, ".git/$path", bytes, MAX_GIT_METADATA_BYTES)
        } else {
            requireCreatableDirectory(parent, name)
            val id = createDocument(parent.id, name, "application/octet-stream")
            val created = child(parent.id, name)
            if (created == null || created.id != id || created.directory) {
                throw ProjectAccessException("文档提供程序无法按原名称新建 .git/$path")
            }
            writeVerified(created, ".git/$path", bytes, MAX_GIT_METADATA_BYTES)
        }
    }

    private fun <T> readGit(action: (ProjectGitStatus, GitStatusEntry) -> T): T = access(refreshModules = false) {
        fun Entry.gitEntry() = GitStatusEntry(id, name, directory, size)
        val git = ProjectGitStatus(
            cacheDirectory = appContext.cacheDir,
            list = { directory -> children(directory.id).map { it.gitEntry() } },
            open = { file ->
                resolver.openInputStream(documentUri(file.id))
                    ?: throw ProjectAccessException("无法读取 Git 工作区文件 ${file.name}")
            },
            checkCancelled = ::checkInterrupted,
        )
        action(git, requireRootDirectory().gitEntry())
    }

    /** The build worker receives project inputs through a single-use URI, never the SAF tree grant. */
    fun writeGradleArchive(output: File) = access(refreshModules = false) {
        var count = 0
        var total = 0L
        val seenDirectories = mutableSetOf<String>()
        java.util.zip.ZipOutputStream(output.outputStream().buffered()).use { zip ->
            fun addDirectory(id: String, prefix: String) {
                check(seenDirectories.add(id)) { "工程包含重复引用的目录" }
                val names = mutableSetOf<String>()
                for (child in children(id)) {
                    checkInterrupted()
                    val name = child.name
                    if (name.startsWith(".env") || name in GRADLE_ARCHIVE_EXCLUDES
                        || name.endsWith(".keystore", true) || name.endsWith(".jks", true)) continue
                    require(validName(name) && names.add(name)) { "工程包含无效或重复文件名" }
                    check(++count <= MAX_ENTRIES) { "工程超过 $MAX_ENTRIES 个文件及目录" }
                    val path = prefix + name
                    check(path.length <= 1024) { "工程路径过长" }
                    if (child.directory) addDirectory(child.id, "$path/") else {
                        zip.putNextEntry(java.util.zip.ZipEntry(path))
                        total += copyFile(child, path, minOf(MAX_SNAPSHOT_FILE_BYTES, MAX_SNAPSHOT_BYTES - total), zip)
                        zip.closeEntry()
                    }
                }
            }
            addDirectory(rootId, "")
        }
    }

    fun createBuildSnapshot(rejectSigningMaterial: Boolean = false): ProjectBuildSnapshot = access {
        val source = findDocument(rootId) ?: throw ProjectAccessException("所选项目目录已移动或删除，请重新选择")
        if (!source.directory || child(rootId, "app")?.directory != true) {
            throw ProjectAccessException("项目缺少 app 模块")
        }
        val snapshot = ProjectBuildSnapshot(Files.createTempDirectory(appContext.cacheDir.toPath(), "android-project-").toFile())
        var totalBytes = 0L
        try {
            walk("", source) { path, document ->
                if (path.isNotEmpty()) {
                    if (rejectSigningMaterial) check(!looksLikeBuildSigningMaterial(path)) {
                        "本机 APK 构建不会打包密钥或口令文件；请将这类文件移出工程目录后重试"
                    }
                    val staged = snapshot.root.toPath().resolve(path).normalize()
                    check(staged.startsWith(snapshot.root.toPath())) { "临时构建路径无效 $path" }
                    if (document.directory) {
                        Files.createDirectories(staged)
                    } else {
                        val fileLimit = minOf(MAX_SNAPSHOT_FILE_BYTES, MAX_SNAPSHOT_BYTES - totalBytes)
                        totalBytes += Files.newOutputStream(staged).use { output ->
                            copyFile(document, path, fileLimit, output)
                        }
                    }
                }
            }
            snapshot
        } catch (error: Throwable) {
            try {
                snapshot.close()
            } catch (cleanupError: IOException) {
                error.addSuppressed(cleanupError)
            }
            throw error
        }
    }

    private fun save(
        path: String,
        existing: Entry?,
        before: String?,
        after: String,
        bytes: ByteArray,
    ): ProjectFileChange {
        if (before == after) return ProjectFileChange(path, before, after)
        if (existing != null) {
            val original = requireNotNull(before)
            recordChange(path, ProjectChangeJournal.Image(existing.id, original), ProjectChangeJournal.Image(existing.id, after)) {
                writeExisting(existing, path, original, bytes)
            }
        } else {
            createDocuments { creation ->
                val parts = path.split('/')
                var parent = rootId
                for ((index, name) in parts.dropLast(1).withIndex()) {
                    val parentPath = parts.take(index + 1).joinToString("/")
                    val current = child(parent, name)
                    if (current == null && parentPath == "app") throw ProjectAccessException("找不到 $parentPath")
                    if (current != null && !current.directory) throw ProjectAccessException("$parentPath 应为目录")
                    parent = (current ?: creation.addDirectory(parent, name, this, parentPath)).id
                }
                creation.addFile(this, parent, path, after, bytes)
            }
        }
        return ProjectFileChange(path, before, after)
    }

    private fun recordChange(
        path: String,
        before: ProjectChangeJournal.Image?,
        after: ProjectChangeJournal.Image,
        action: ((String) -> Unit) -> Unit,
    ) {
        if (changes == null) action { } else changes.record(path, before, after, journalTarget, action)
    }

    private fun requireWritable(file: Entry, path: String) {
        if (file.flags and Document.FLAG_SUPPORTS_WRITE == 0) {
            throw ProjectAccessException("文档提供程序将 $path 标记为只读")
        }
    }

    private fun writeExisting(file: Entry, path: String, before: String, bytes: ByteArray) {
        requireWritable(file, path)
        try {
            writeVerified(file, path, bytes)
        } catch (error: Exception) {
            try {
                val original = before.toByteArray(Charsets.UTF_8)
                if (!readBytes(file, path, cancellable = false).contentEquals(original)) {
                    writeVerified(file, path, original)
                }
            } catch (restoreError: Exception) {
                error.addSuppressed(restoreError)
                throw ProjectMutationUncertain("保存 $path 失败，无法确认原内容是否已经恢复", error)
            }
            throw error
        }
    }

    private fun writeVerified(file: Entry, path: String, bytes: ByteArray, limit: Long = MAX_TEXT_BYTES) {
        // SAF does not expose an atomic replacement operation. Verify the provider saved every byte.
        (resolver.openOutputStream(documentUri(file.id), "wt") ?: throw ProjectAccessException("无法写入 $path"))
            .use { it.write(bytes) }
        if (!readBytes(file, path, cancellable = false, limit = limit).contentEquals(bytes)) {
            throw ProjectAccessException("写入内容校验失败 $path")
        }
    }

    private fun readText(file: Entry, path: String, limit: Long = MAX_TEXT_BYTES): String {
        val bytes = readBytes(file, path, limit = limit)
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (error: CharacterCodingException) {
            throw ProjectAccessException("$path 须为 UTF-8 文本", error)
        }
        if (!isText(text)) throw ProjectAccessException("$path 须为 UTF-8 文本")
        return text
    }

    private fun readBytes(file: Entry, path: String, cancellable: Boolean = true, limit: Long = MAX_TEXT_BYTES): ByteArray {
        val output = ByteArrayOutputStream()
        copyFile(file, path, limit, output, cancellable)
        return output.toByteArray()
    }

    private fun copyFile(file: Entry, path: String, limit: Long, output: OutputStream, cancellable: Boolean = true): Long {
        return openFile(file, path).use {
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                if (cancellable) checkInterrupted()
                val read = it.read(buffer)
                if (read < 0) break
                total += read
                if (total > limit) throw ProjectFileLimitException(path)
                output.write(buffer, 0, read)
            }
            total
        }
    }

    private fun openFile(file: Entry, path: String): InputStream {
        check(!file.directory) { "$path 是目录" }
        if (file.flags and Document.FLAG_VIRTUAL_DOCUMENT != 0) {
            throw ProjectAccessException("$path 是虚拟文档，无法读取原始文件")
        }
        return resolver.openInputStream(documentUri(file.id)) ?: throw ProjectAccessException("无法读取 $path")
    }

    private fun requireDocument(path: String): Entry = resolve(path) ?: throw ProjectAccessException("找不到 $path")

    private fun resolve(path: String, bounded: Boolean = true): Entry? {
        if (path.isEmpty()) return findDocument(rootId)
        val parts = path.split('/')
        var parent = rootId
        for ((index, name) in parts.withIndex()) {
            val entry = child(parent, name, bounded) ?: return null
            if (index == parts.lastIndex) return entry
            if (!entry.directory) throw ProjectAccessException("$name 应为目录")
            parent = entry.id
        }
        return null
    }

    private fun child(parent: String, name: String, bounded: Boolean = true): Entry? {
        return scanChildren(parent) { cursor ->
            var count = 0
            var match: Entry? = null
            while (cursor.moveToNext()) {
                checkInterrupted()
                if (bounded) require(count++ < MAX_ENTRIES) { "单个目录超过 $MAX_ENTRIES 个项目" }
                if (cursor.getString(1) != name) continue
                if (match != null) throw ProjectAccessException("目录存在重名项目 $name")
                match = cursor.entry()
            }
            match
        }
    }

    private inline fun <T> createDocuments(action: (ProjectCreation) -> T): T {
        val creation = ProjectCreation()
        try {
            val result = action(creation)
            checkInterrupted()
            return result
        } catch (error: Exception) {
            creation.rollback(error)
            throw error
        }
    }

    private inner class ProjectCreation {
        private val created = mutableListOf<CreatedDocument>()
        private val createdIds = mutableSetOf<String>()

        fun addDirectory(
            parentId: String,
            name: String,
            owner: AndroidProjectTree = this@AndroidProjectTree,
            path: String? = null,
            onlyNewSiblings: Boolean = false,
        ): Entry {
            if (path == null) return add(parentId, name, Document.MIME_TYPE_DIR, onlyNewSiblings)
            lateinit var entry: Entry
            owner.recordChange(path, null, ProjectChangeJournal.Image(null, null)) { identified ->
                entry = add(parentId, name, Document.MIME_TYPE_DIR, onlyNewSiblings, owner.changes, path, identified = identified)
            }
            return entry
        }

        fun addFile(owner: AndroidProjectTree, parentId: String, path: String, content: String, bytes: ByteArray, onlyNewSiblings: Boolean = false) {
            owner.recordChange(path, null, ProjectChangeJournal.Image(null, content)) { identified ->
                val entry = add(parentId, path.substringAfterLast('/'), "application/octet-stream", onlyNewSiblings,
                    owner.changes, path, bytes, identified)
                owner.writeVerified(entry, path, bytes)
            }
        }

        private fun add(
            parentId: String,
            name: String,
            mimeType: String,
            onlyNewSiblings: Boolean,
            ownerChanges: ProjectChangeJournal.Edit? = null,
            path: String? = null,
            bytes: ByteArray? = null,
            identified: (String) -> Unit = {},
        ): Entry {
            checkInterrupted()
            val siblings = children(parentId)
            if (siblings.any { it.name == name }) throw ProjectAccessException("此项目已存在 $name")
            if (onlyNewSiblings && siblings.any { it.id !in createdIds }) {
                throw ProjectAccessException("初始化期间目录内容发生变化，请选择空目录后重试")
            }
            val id = createDocument(parentId, name, mimeType)
            if (id == rootId || siblings.any { it.id == id } || !createdIds.add(id)) {
                throw ProjectAccessException("文档提供程序返回了已存在的项目 $name")
            }
            created += CreatedDocument(parentId, id, name, ownerChanges, path, bytes)
            identified(id)
            val entry = child(parentId, name)
            if (entry == null || entry.id != id || entry.directory != (mimeType == Document.MIME_TYPE_DIR)) {
                throw ProjectAccessException("文档提供程序无法按原名称新建 $name")
            }
            return entry
        }

        fun rollback(error: Exception) {
            val retained = mutableListOf<String>()
            for (document in created.asReversed()) {
                try {
                    val entry = children(document.parentId, cancellable = false).firstOrNull { it.id == document.id }
                    if (entry != null) {
                        if (entry.directory && children(entry.id, cancellable = false).isNotEmpty()) {
                            retained += document.name
                            continue
                        }
                        if (!entry.directory && document.changes != null) {
                            val current = readBytes(entry, requireNotNull(document.path), cancellable = false)
                            if (current.isNotEmpty() && !current.contentEquals(document.bytes)) {
                                retained += document.name
                                continue
                            }
                        }
                        delete(entry)
                    }
                    document.changes?.rolledBack(requireNotNull(document.path), document.id)
                } catch (cleanupError: Exception) {
                    error.addSuppressed(cleanupError)
                    retained += document.name
                }
            }
            if (retained.isNotEmpty()) {
                throw ProjectMutationUncertain("创建未完成，无法清理部分新建项：${retained.joinToString()}", error)
            }
        }
    }

    private data class CreatedDocument(
        val parentId: String,
        val id: String,
        val name: String,
        val changes: ProjectChangeJournal.Edit?,
        val path: String?,
        val bytes: ByteArray?,
    )

    private fun createDocument(parentId: String, name: String, mimeType: String): String {
        val parent = findDocument(parentId) ?: throw ProjectAccessException("父目录已移动或删除")
        requireCreatableDirectory(parent, name)
        val created = DocumentsContract.createDocument(resolver, documentUri(parentId), mimeType, name)
            ?: throw ProjectAccessException("无法创建 $name")
        return DocumentsContract.getDocumentId(created)
    }

    private fun requireCreatableDirectory(parent: Entry, name: String) {
        if (!parent.directory || parent.flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0) {
            throw ProjectAccessException("无法在 ${parent.name} 创建 $name")
        }
    }

    private fun delete(entry: Entry) {
        if (!DocumentsContract.deleteDocument(resolver, documentUri(entry.id))) {
            throw ProjectAccessException("无法清理未完成写入的文件 ${entry.name}")
        }
    }

    private fun walk(
        path: String,
        document: Entry,
        visit: (String, Entry) -> Unit,
    ) {
        var visited = 0
        val ancestors = mutableSetOf<String>()
        fun walkEntry(relative: String, entry: Entry) {
            require(++visited <= MAX_ENTRIES) { "所选范围超过 $MAX_ENTRIES 个目录及文件，请指定更小的路径" }
            checkInterrupted()
            if (relative.isNotEmpty()) {
                requirePath(relative)
            }
            if (isProjectDir(relative) && !entry.directory) throw ProjectAccessException("$relative 应为目录")
            if (isConfigFile(relative) && entry.directory) throw ProjectAccessException("$relative 应为文件")
            visit(relative, entry)
            if (!entry.directory) return
            if (!ancestors.add(entry.id)) throw ProjectAccessException("项目目录包含循环引用 $relative")
            val names = mutableSetOf<String>()
            for (child in children(entry.id)) {
                val childPath = if (relative.isEmpty()) child.name else "$relative/${child.name}"
                if (!inProjectScope(childPath)) continue
                require(validName(child.name)) { "项目中包含无效文件名" }
                if (!names.add(child.name)) throw ProjectAccessException("目录存在重名项目 $childPath")
                walkEntry(childPath, child)
            }
            ancestors.remove(entry.id)
        }
        walkEntry(path, document)
    }

    private fun children(id: String, cancellable: Boolean = true, bounded: Boolean = true): List<Entry> {
        return scanChildren(id) { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    if (cancellable) checkInterrupted()
                    if (bounded) require(size < MAX_ENTRIES) { "单个目录超过 $MAX_ENTRIES 个项目" }
                    add(cursor.entry())
                }
            }
        }
    }

    private inline fun <T> scanChildren(id: String, read: (Cursor) -> T): T =
        query(DocumentsContract.buildChildDocumentsUriUsingTree(grantUri, id), read)

    private fun findDocument(id: String): Entry? = query(documentUri(id)) { cursor ->
        if (cursor.moveToFirst()) cursor.entry() else null
    }

    private fun documentUri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(grantUri, id)

    private inline fun <T> query(target: Uri, read: (Cursor) -> T): T =
        (resolver.query(target, COLUMNS, null, null, null)
            ?: throw ProjectAccessException("无法打开项目目录或文件，请检查其是否可用")).use { cursor ->
            val result = read(cursor)
            if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) {
                throw ProjectAccessException("文档提供程序正在加载项目，请稍后重试")
            }
            result
        }

    private fun Cursor.entry() = Entry(
        id = getString(0) ?: throw ProjectAccessException("文档提供程序返回无效的文件标识"),
        name = getString(1) ?: throw ProjectAccessException("文档提供程序返回无效的文件名"),
        directory = getString(2) == Document.MIME_TYPE_DIR,
        flags = getInt(3),
        size = if (isNull(4)) null else getLong(4).takeIf { it >= 0 },
    )

    private fun checkProjectAccess(write: Boolean) {
        checkInterrupted()
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
        if (appContext.checkUriPermission(grantUri, Process.myPid(), Process.myUid(), flags) != PackageManager.PERMISSION_GRANTED) {
            throw ProjectAccessException("项目目录授权已失效或权限不足，请重新选择目录")
        }
    }

    private inline fun <T> access(
        write: Boolean = false,
        refreshModules: Boolean = true,
        action: () -> T,
    ): T = synchronized(projectLock) {
        try {
            checkProjectAccess(write)
            if (refreshModules) refreshProjectModules()
            action()
        } catch (error: SecurityException) {
            throw ProjectAccessException("项目目录授权已失效或权限不足，请重新选择目录", error)
        }
    }

    private fun refreshProjectModules() {
        val settingsPath = "settings.gradle.kts"
        val rootEntries = children(rootId)
        val settings = rootEntries.firstOrNull { !it.directory && it.name == settingsPath }
        val declared = if (settings == null) emptySet() else try {
            readGradleSettings(readText(settings, settingsPath)).modules
        } catch (_: IllegalArgumentException) {
            emptySet()
        } catch (_: IllegalStateException) {
            emptySet()
        }
        // Existing Gradle projects may use build scripts outside the embedded compiler's subset.
        val existing = if (settings != null || rootEntries.any { !it.directory && it.name == "settings.gradle" }) {
            rootEntries.asSequence()
                .filter { it.directory && GRADLE_MODULE.matches(it.name) && it.name !in setOf("gradle", "buildSrc") &&
                    ProjectRepositoryContext.allowsDirectory(it.name) }
                .filter { module -> children(module.id).any { !it.directory && it.name in GRADLE_BUILD_SCRIPTS } }
                .map(Entry::name).toSet()
        } else emptySet()
        modules = setOf("app") + declared + existing
    }

    private fun hasWriteGrant(): Boolean = appContext.checkUriPermission(
        grantUri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
    ) == PackageManager.PERMISSION_GRANTED

    private data class Entry(val id: String, val name: String, val directory: Boolean, val flags: Int, val size: Long?)

    private fun scopedPath(path: String): String {
        val module = path.substringBefore('/')
        if (module !in modules) return path
        return "app" + path.removePrefix(module)
    }

    private fun isProjectDir(path: String) = scopedPath(path) in setOf("app", "app/src", "app/src/main", "app/src/test", "gradle")

    private fun isConfigFile(path: String) = scopedPath(path).let { it in CONFIG_FILES || GRADLE_SCRIPT.matches(it) }

    private fun inProjectScope(path: String) = isProjectDir(path) || isConfigFile(path) ||
        scopedPath(path).let { it.startsWith("app/src/main/") || it.startsWith("app/src/test/") }

    private fun isValidPath(path: String): Boolean {
        val parts = path.split('/')
        return path.length <= 1024 && parts.size <= 40 && parts.all(::validName)
    }

    private fun requirePath(path: String) {
        require(isValidPath(path) && inProjectScope(path)) { "请使用已声明模块的 src/main、src/test 或工程 Gradle 配置路径" }
    }

    private fun requireFilePath(path: String) {
        requirePath(path)
        require(!isProjectDir(path)) { "$path 是目录" }
        require(ProjectRepositoryContext.allowsDirectory(path)) { "此文件受保护，无法打开 $path" }
    }


    private companion object {
        val projectLock = Any()
        const val MAX_TEXT_BYTES = 1024L * 1024
        const val MAX_GIT_METADATA_BYTES = 64L * 1024 * 1024
        const val MAX_PATCH_FILE_BYTES = 48 * 1024
        const val MAX_SNAPSHOT_BYTES = 64L * 1024 * 1024
        const val MAX_SNAPSHOT_FILE_BYTES = 16L * 1024 * 1024
        const val MAX_ENTRIES = 4096
        private val GRADLE_ARCHIVE_EXCLUDES = setOf(
            ".git", ".gradle", ".kotlin", ".idea", ".ssh", ".aws", "build", "out", "node_modules",
            "local.properties", "signing.properties", "keystore.properties", "secrets.properties",
        )
        val CONFIG_FILES = setOf("gradle.properties", "app/gradle.properties", "app/proguard-rules.pro", "gradle/libs.versions.toml")
        val GRADLE_SCRIPT = Regex("(?:app/)?[^/]+\\.gradle(?:\\.kts)?")
        val GRADLE_MODULE = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")
        val GRADLE_BUILD_SCRIPTS = setOf("build.gradle", "build.gradle.kts")
        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS, Document.COLUMN_SIZE,
        )

        fun validName(name: String) = name.length in 1..255 && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }

        fun isText(text: String) = text.none { it.isISOControl() && it !in "\t\r\n\u000C" }

        fun textBytes(text: String, path: String): ByteArray {
            require(text.length <= MAX_TEXT_BYTES && isText(text) && Charsets.UTF_8.newEncoder().canEncode(text)) {
                "$path 须为不超过 1 MiB 的 UTF-8 文本"
            }
            return text.toByteArray(Charsets.UTF_8).also {
                require(it.size <= MAX_TEXT_BYTES) { "$path 超过 1 MiB" }
            }
        }

        fun patchTextBytes(text: String, path: String): ByteArray {
            require(text.length <= MAX_PATCH_FILE_BYTES) { "$path 的补丁文本超过 48 KiB" }
            return textBytes(text, path).also {
                require(it.size <= MAX_PATCH_FILE_BYTES) { "$path 的补丁文本超过 48 KiB" }
            }
        }

        fun checkInterrupted() {
            if (Thread.currentThread().isInterrupted) throw CancellationException("项目操作已取消")
        }
    }
}
