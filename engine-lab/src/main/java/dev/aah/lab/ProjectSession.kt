package dev.aah.lab

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.IOException
import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val CROSS_REGISTRY = "cross_project_grants_1"
private const val CROSS_STORAGE = "com.android.externalstorage.documents"

internal data class ProjectGrants(val project: String?, val workspace: String?) {
    val projectUsesWorkspace: Boolean
        get() = workspace != null && workspace == project

    fun unusedAfter(next: ProjectGrants): Set<String> =
        setOfNotNull(project, workspace) - setOfNotNull(next.project, next.workspace)
}

internal data class ProjectGrantRemoval(
    val workspace: Boolean,
    val target: Uri,
    val name: String,
    val selection: Long,
    val links: StudioProjectUnlink,
    val clearedProject: String?,
    val retained: List<String>,
)

/** A shared tree survives until its final user leaves. Only release bits acquired for links. */
internal fun StudioProjectRegistry.unusedPermissions(used: Set<String>) = ownedPermissions.filterKeys { it !in used }

private fun Uri.treeGrant(): String? {
    val provider = authority ?: return null
    if (scheme != ContentResolver.SCHEME_CONTENT || !DocumentsContract.isTreeUri(this)) return null
    return DocumentsContract.buildTreeDocumentUri(provider, DocumentsContract.getTreeDocumentId(this)).toString()
}

internal class ProjectSession(
    private val app: Context,
    private val pinned: StudioTaskRecord? = null,
    private val owner: ProjectSession? = null,
) {
    private data class Directories(
        val project: Uri?,
        val projectName: String,
        val workspace: Uri?,
        val workspaceName: String,
    ) {
        fun grants() = ProjectGrants(project?.treeGrant(), workspace?.treeGrant())
    }

    private val prefs = app.getSharedPreferences("android-project", Context.MODE_PRIVATE)
    private val resolver = app.contentResolver
    private val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val selecting = Mutex()
    @Volatile private var crossRegistry = if (pinned == null) StudioProjectRegistry.fromJson(prefs.getString(CROSS_REGISTRY, null))
        else StudioProjectRegistry()
    private var shownCrossRegistry by mutableStateOf(crossRegistry)
    // Directory removal supersedes any provider validation still in flight.
    @Volatile private var selection = 0L
    private var directories by mutableStateOf(
        Directories(
            prefs.getString("tree", null)?.let(Uri::parse),
            prefs.getString("name", "").orEmpty(),
            prefs.getString("workspace_tree", null)?.let(Uri::parse),
            prefs.getString("workspace_name", "").orEmpty(),
        )
    )
    init {
        pinned?.let {
            val child = it.run?.child.orEmpty()
            val project = it.target?.takeIf { _ -> it.scope.mode == TaskMode.PROJECT || child.isNotBlank() }
            val workspace = it.scope.target.takeIf { _ -> it.scope.mode == TaskMode.NEW_PROJECT }
            directories = Directories(project?.let(Uri::parse), it.run?.project.orEmpty(),
                workspace?.let(Uri::parse), it.run?.project.orEmpty())
        }
    }
    val uri: Uri? get() = directories.project
    val directorySelection: Long get() = selection
    val name: String get() = directories.projectName
    val workspaceUri: Uri? get() = directories.workspace
    val workspaceName: String get() = directories.workspaceName
    val secondaryProjects: List<StudioProjectRoot> get() = shownCrossRegistry.group(uri?.toString())?.secondary.orEmpty()
    var apk: ProjectApk? by mutableStateOf<ProjectApk?>(if (pinned == null) restoreApk() else owner?.apk?.takeIf { owner.uri == uri })
        private set


    /** Only the explicit secondary-directory picker may call this. Switching primary never adds a root. */
    suspend fun addSecondary(value: Uri, expectedPrimary: Uri? = uri): StudioProjectRoot =
        withContext(Dispatchers.Main.immediate) {
            check(pinned == null && owner == null) { "只能在工程页添加副工程" }
            val primaryUri = requireNotNull(expectedPrimary) { "请先选择主工程" }
            if (primaryUri != uri) throw ProjectAccessException("主工程已切换，请重新选择副工程")
            val request = ++selection
            selecting.withLock {
                requireCurrent(request)
                val primary = crossRoot(primaryUri)
                val selected = crossRoot(value, direct = true)
                if (primary.key == selected.key) throw ProjectAccessException("副工程不能与主工程是同一目录")
                val prior = crossRegistry.group(primaryUri.toString())
                val previous = prior?.secondary.orEmpty()
                val existing = previous.singleOrNull { it.id == studioProjectId(selected.key) }
                if (existing != null && existing.uri != value.toString()) {
                    throw ProjectAccessException("已通过另一个目录授权选择该副工程")
                }
                if (existing == null && previous.size >= MAX_SECONDARY_PROJECTS) {
                    throw ProjectAccessException("每个主工程最多添加 $MAX_SECONDARY_PROJECTS 个副工程")
                }
                val held = persistedCrossGrant(selected)?.modes() ?: 0
                val missing = flags and held.inv()
                if (!hasCrossPermission(selected.grant)) {
                    throw ProjectAccessException("副工程需要系统授予读取和写入权限，请选择可写目录")
                }
                var acquired = 0
                var saved = false
                try {
                    if (missing != 0) {
                        resolver.takePersistableUriPermission(selected.grant, missing)
                        acquired = missing
                    }
                    val (primaryTime, selectedTime, label) = withContext(Dispatchers.IO) {
                        val primaryTime = checkCrossGrant(primary)
                        AndroidProjectTree(app, primary.uri).checkWorkspaceAccess()
                        val selectedTime = checkCrossGrant(selected)
                        AndroidProjectTree(app, selected.uri).checkWorkspaceAccess()
                        requireSeparateRoots(primary, selected)
                        for (other in previous) {
                            if (other.id != existing?.id) {
                                val registered = crossRoot(Uri.parse(other.uri))
                                checkCrossGrant(registered, other)
                                requireSeparateRoots(registered, selected)
                            }
                        }
                        Triple(primaryTime, selectedTime, SelectedDocument.displayName(resolver, selected.document))
                    }
                    requireCurrent(request)
                    if (checkCrossGrant(primary) != primaryTime || checkCrossGrant(selected) != selectedTime) {
                        throw ProjectAccessException("目录授权已变化，请重新选择")
                    }
                    val primaryRecord = prior?.primary?.takeIf { it.matchesPersistedTime(primaryTime) }
                        ?: StudioProjectRoot.newGrant(primary.key, name, primaryUri.toString(), primaryTime)
                    val secondary = existing?.takeIf { acquired == 0 && it.matchesPersistedTime(selectedTime) }
                        ?: StudioProjectRoot.newGrant(selected.key, label, value.toString(), selectedTime)
                    val roots = if (existing == null) previous + secondary
                        else previous.map { if (it.id == existing.id) secondary else it }
                    val group = StudioTaskProjects(primaryRecord, Collections.unmodifiableList(roots))
                    saveCrossRegistry(crossRegistry.updated(group, selected.grant.toString(), acquired))
                    saved = true
                    secondary
                } catch (failure: SecurityException) {
                    throw ProjectAccessException("系统没有提供可持久保存的副工程读写授权，请重新选择", failure)
                } finally {
                    // Never release permission bits that this picker did not acquire.
                    if (!saved && acquired != 0) release(selected.grant, acquired)
                }
            }
        }

    @MainThread
    fun removeSecondary(id: String, expectedPrimary: Uri? = uri) {
        check(pinned == null && owner == null) { "只能在工程页移除副工程" }
        if (expectedPrimary == null || expectedPrimary != uri) {
            throw ProjectAccessException("主工程已切换，请重新选择要移除的副工程")
        }
        val next = crossRegistry.withoutSecondary(expectedPrimary.toString(), id)
        if (next === crossRegistry) return
        selection++
        saveCrossRegistry(next)
    }

    /** No provider traversal in the UI submission path; the worker repeats and deepens these checks. */
    @MainThread
    fun freezeTaskProjects(primary: Uri): StudioTaskProjects? {
        val group = crossRegistry.group(primary.toString())?.takeIf { it.secondary.isNotEmpty() } ?: return null
        if (uri != primary || pinned != null) throw ProjectAccessException("主工程已切换，请重新提交")
        for (root in listOf(group.primary) + group.secondary) {
            checkCrossGrant(crossRoot(Uri.parse(root.uri)), root)
        }
        return group
    }

    /** Run on IO at actual dispatch, not only when the dialog/engine first opens. */
    fun validateTaskProject(snapshot: StudioTaskProjects, projectId: String): StudioProjectRoot {
        owner?.let { return it.validateTaskProject(snapshot, projectId) }
        val expected = crossRegistry.expected(snapshot, projectId)
        val primary = crossRoot(Uri.parse(snapshot.primary.uri))
        val target = crossRoot(Uri.parse(expected.uri))
        checkCrossGrant(primary, snapshot.primary)
        if (expected.id != snapshot.primary.id) {
            checkCrossGrant(target, expected)
            requireSeparateRoots(primary, target)
        }
        // Active pairs in the frozen task stay disjoint, even when dispatching to the primary.
        // Revoked or independently reauthorized roots are not valid participants in this task.
        val current = crossRegistry.group(snapshot.primary.uri)?.secondary.orEmpty()
        for (sibling in snapshot.secondary) {
            if (sibling.id == expected.id || current.none { it.sameGrant(sibling) }) continue
            val siblingRoot = crossRoot(Uri.parse(sibling.uri))
            val permissions = persistedCrossGrant(siblingRoot) ?: continue
            if (permissions.modes() != flags || !sibling.matchesPersistedTime(permissions.persistedTime) ||
                !hasCrossPermission(siblingRoot.grant)) continue
            requireSeparateRoots(siblingRoot, target)
        }
        AndroidProjectTree(app, target.uri).checkWorkspaceAccess()
        checkCrossGrant(primary, snapshot.primary)
        checkCrossGrant(target, expected)
        return crossRegistry.expected(snapshot, projectId)
    }

    private data class LocalCrossRoot(val uri: Uri, val grant: Uri, val document: Uri, val key: String)

    private fun crossRoot(value: Uri, direct: Boolean = false): LocalCrossRoot {
        val parts = value.pathSegments
        val validShape = parts.firstOrNull() == "tree" && (parts.size == 2 ||
            !direct && parts.size == 4 && parts[2] == "document")
        if (!validShape || value.scheme != ContentResolver.SCHEME_CONTENT ||
            value.authority != CROSS_STORAGE || value.encodedQuery != null || value.encodedFragment != null) {
            throw ProjectAccessException("跨工程仅支持系统文件中的内部存储或 SD 卡；请选择独立目录")
        }
        val provider = app.packageManager.resolveContentProvider(CROSS_STORAGE, PackageManager.MATCH_SYSTEM_ONLY)
        if (provider == null) throw ProjectAccessException("当前设备无法确认系统本地目录提供程序")
        val treeId = DocumentsContract.getTreeDocumentId(value)
        val fileId = if (parts.size == 4) DocumentsContract.getDocumentId(value) else treeId
        val grant = DocumentsContract.buildTreeDocumentUri(CROSS_STORAGE, treeId)
        val document = DocumentsContract.buildDocumentUriUsingTree(grant, fileId)
        if (value != (if (parts.size == 4) document else grant)) {
            throw ProjectAccessException("请通过系统目录选择器重新授权此工程")
        }
        return LocalCrossRoot(value, grant, document, ProjectChangeJournal.projectKey(value))
    }

    private fun persistedCrossGrant(root: LocalCrossRoot) =
        resolver.persistedUriPermissions.singleOrNull { it.uri == root.grant }

    private fun hasCrossPermission(grant: Uri): Boolean =
        app.checkUriPermission(grant, Process.myPid(), Process.myUid(), flags) == PackageManager.PERMISSION_GRANTED

    private fun checkCrossGrant(root: LocalCrossRoot, expected: StudioProjectRoot? = null): Long {
        val actual = persistedCrossGrant(root)
        if (actual == null || !validStudioPersistedAccess(
                actual.isReadPermission, actual.isWritePermission, hasCrossPermission(root.grant), actual.persistedTime,
            )) {
            throw ProjectAccessException("工程目录的持久读写授权已失效，请重新选择并发起任务")
        }
        if (expected != null && (expected.id != studioProjectId(root.key) ||
                !expected.matchesPersistedTime(actual.persistedTime))) {
            throw ProjectAccessException("工程目录已重新授权，请重新发起任务")
        }
        return actual.persistedTime
    }

    private fun requireSeparateRoots(first: LocalCrossRoot, second: LocalCrossRoot) {
        // The AOSP system local-files provider compares canonical files, including storage aliases.
        // That implementation accepts a root as its own descendant. Verify the provider can
        // confirm each original root before interpreting negative cross-root answers.
        val overlaps = try {
            studioProjectRootsOverlap(first.document, second.document) { parent, child ->
                DocumentsContract.isChildDocument(resolver, parent, child)
            }
        } catch (failure: ProjectAccessException) {
            throw failure
        } catch (failure: IOException) {
            throw ProjectAccessException("系统无法确认两个工程目录是否独立", failure)
        } catch (failure: RuntimeException) {
            throw ProjectAccessException("系统无法确认两个工程目录是否独立", failure)
        }
        if (overlaps) throw ProjectAccessException("工程目录不能相同或互为父子目录，请选用彼此独立的目录")
    }

    private fun StudioProjectRegistry.registeredGrants(): Set<String> = groups.flatMap { group ->
        (listOf(group.primary) + group.secondary).mapNotNull { Uri.parse(it.uri).treeGrant() }
    }.toSet()

    private fun saveCrossRegistry(next: StudioProjectRegistry, active: Directories = directories) {
        val used = next.registeredGrants() + setOfNotNull(active.grants().project, active.grants().workspace)
        val unused = next.unusedPermissions(used)
        val retained = next.copy(ownedPermissions = next.ownedPermissions - unused.keys)
        if (retained != crossRegistry) {
            if (!prefs.edit().putString(CROSS_REGISTRY, retained.toJson()).commit()) {
                throw ProjectAccessException("未能保存跨工程授权变更，请重试")
            }
            crossRegistry = retained
            shownCrossRegistry = retained
        }
        for ((uri, modes) in unused) release(Uri.parse(uri), modes)
    }

    private fun keepGrantForSingleProject(value: Uri) {
        // An independent primary/workspace selection owns this grant from now on, just as it
        // would without cross-project mode. Removing a cross-project link must not drop it.
        val grant = value.treeGrant() ?: return
        if (pinned == null && grant in crossRegistry.ownedPermissions) {
            saveCrossRegistry(crossRegistry.copy(ownedPermissions = crossRegistry.ownedPermissions - grant))
        }
    }

    suspend fun select(value: Uri) = selectDirectory(value, workspace = false)

    suspend fun selectWorkspace(value: Uri) = selectDirectory(value, workspace = true)

    private suspend fun selectDirectory(value: Uri, workspace: Boolean) = withContext(Dispatchers.Main.immediate) {
        require(value.pathSegments.size == 2 && value.treeGrant() != null) { "请通过系统选择目录" }
        val request = ++selection
        selecting.withLock {
            requireCurrent(request)
            val held = resolver.persistedUriPermissions.firstOrNull { it.uri == value }?.modes() ?: 0
            val writable = app.checkUriPermission(
                value, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            ) == PackageManager.PERMISSION_GRANTED
            val requested = if (workspace || writable) flags else Intent.FLAG_GRANT_READ_URI_PERMISSION
            val missing = requested and held.inv()
            if (missing != 0) resolver.takePersistableUriPermission(value, missing)
            var selected = false
            try {
                val label = withContext(Dispatchers.IO) {
                    val tree = AndroidProjectTree(app, value)
                    if (workspace) tree.checkWorkspaceAccess() else tree.checkAccess()
                    val doc = DocumentsContract.buildDocumentUriUsingTree(value, DocumentsContract.getTreeDocumentId(value))
                    SelectedDocument.displayName(resolver, doc)
                }
                requireCurrent(request)
                keepGrantForSingleProject(value)
                updateDirectories(
                    if (workspace) directories.copy(workspace = value, workspaceName = label)
                    else directories.copy(project = value, projectName = label)
                )
                selected = true
            } finally {
                if (!selected && missing != 0) release(value, missing)
            }
        }
    }

    suspend fun activateWorkspaceChild(child: AndroidProjectTree, displayName: String) = withContext(Dispatchers.Main.immediate) {
        require(displayName.isNotBlank()) { "项目名称不能为空" }
        val request = ++selection
        selecting.withLock {
            requireCurrent(request)
            val workspace = checkNotNull(workspaceUri) { "请先选择工作区" }
            val grant = checkNotNull(workspace.treeGrant()) { "工作区目录授权已失效，请重新选择" }
            val parts = child.uri.pathSegments
            require(parts.size == 4 && parts[2] == "document" && child.uri.treeGrant() == grant &&
                parts[3] != DocumentsContract.getTreeDocumentId(workspace)) { "项目须使用当前工作区的目录授权" }
            val value = DocumentsContract.buildDocumentUriUsingTree(workspace, parts[3])
            withContext(Dispatchers.IO) {
                check(resolver.persistedUriPermissions.any { it.uri.treeGrant() == grant && it.modes() == flags }) {
                    "工作区目录授权已失效，请重新选择"
                }
                AndroidProjectTree(app, value).checkAccess()
            }
            requireCurrent(request)
            updateDirectories(directories.copy(project = value, projectName = displayName), discardApk = true)
        }
    }

    private fun afterRemoval(workspace: Boolean): Directories {
        if (!workspace) return directories.copy(project = null, projectName = "")
        val next = directories.copy(workspace = null, workspaceName = "")
        return if (directories.grants().projectUsesWorkspace) next.copy(project = null, projectName = "") else next
    }

    @MainThread fun previewRemoval(workspace: Boolean): ProjectGrantRemoval {
        val target = requireNotNull(if (workspace) workspaceUri else uri) { "目录已切换，请重新选择" }
        val label = if (workspace) workspaceName else name
        val links = if (workspace) {
            crossRegistry.withoutWorkspace(requireNotNull(target.treeGrant())) { Uri.parse(it).treeGrant() }
        } else {
            // The same document can be opened directly or as a child of a workspace.
            crossRegistry.withoutProject(studioProjectId(ProjectChangeJournal.projectKey(target)))
        }
        val next = afterRemoval(workspace)
        val affected = linkedMapOf(target to label)
        uri?.let { affected[it] = name }
        for (group in links.affected) {
            if (links.remaining.group(group.primary.uri) == null) {
                affected.putIfAbsent(Uri.parse(group.primary.uri), group.primary.studioTaskLabel())
            }
            for (root in group.secondary) affected.putIfAbsent(Uri.parse(root.uri), root.studioTaskLabel())
        }
        return ProjectGrantRemoval(workspace, target, label, selection, links, name.takeIf { uri != next.project },
            retainedAccess(links.remaining, next, affected))
    }

    private fun retainedAccess(
        registry: StudioProjectRegistry, next: Directories, affected: Map<Uri, String>,
    ): List<String> {
        val registered = registry.registeredGrants()
        val active = next.grants()
        val dropped = directories.grants().unusedAfter(active) - registered
        val unused = registry.unusedPermissions(registered + setOfNotNull(active.project, active.workspace))
        val kept = resolver.persistedUriPermissions.mapNotNull { permission ->
            val grant = permission.uri.treeGrant() ?: return@mapNotNull null
            val modes = permission.modes() and (unused[grant] ?: 0).inv()
            if (grant in dropped || modes == 0) null else Uri.parse(grant) to modes
        }
        val documents = mutableSetOf<String>()
        return buildList {
            for ((root, label) in affected) {
                val original = root.treeGrant() ?: continue
                val key = ProjectChangeJournal.projectKey(root)
                if (!documents.add(key)) continue
                for ((grant, modes) in kept) {
                    if (grant.toString() != original && grant.toString() != key && !grant.containsLocalDocument(root)) continue
                    val via = when {
                        grant == next.workspace -> "工作区「${next.workspaceName}」"
                        grant.toString() in registered -> "共享目录授权"
                        else -> "独立目录授权"
                    }
                    val access = when (modes) {
                        flags -> "读写"
                        Intent.FLAG_GRANT_READ_URI_PERMISSION -> "读取"
                        else -> "写入"
                    }
                    add("仍可通过$via$access「$label」")
                }
            }
        }.distinct()
    }

    private fun Uri.containsLocalDocument(root: Uri): Boolean {
        if (authority != CROSS_STORAGE || root.authority != CROSS_STORAGE) return false
        // Only the local storage provider uses volume-relative paths as document IDs.
        val parent = DocumentsContract.getTreeDocumentId(this).trimEnd('/')
        val child = root.lastPathSegment ?: return false
        return child.startsWith(if (parent.endsWith(':')) parent else "$parent/")
    }

    @MainThread fun forget() { if (uri != null) forget(previewRemoval(workspace = false)) }

    @MainThread fun forgetWorkspace() { if (workspaceUri != null) forget(previewRemoval(workspace = true)) }

    @MainThread fun forget(removal: ProjectGrantRemoval) {
        requireCurrent(removal.selection)
        if (previewRemoval(removal.workspace) != removal) {
            throw ProjectAccessException("目录或授权已变化，请重新核对移除范围")
        }
        selection++
        val next = afterRemoval(removal.workspace)
        if (pinned == null) saveCrossRegistry(removal.links.remaining, next)
        updateDirectories(next, discardApk = uri != next.project, discardGrant = true)
    }

    suspend fun reopen(target: Uri, label: String) = withContext(Dispatchers.Main.immediate) {
        val request = ++selection
        selecting.withLock {
            val grant = requireNotNull(target.treeGrant())
            check(resolver.persistedUriPermissions.any { it.isReadPermission && it.uri.treeGrant() == grant }) {
                "请重新授权该作品对应的原目录"
            }
            withContext(Dispatchers.IO) { AndroidProjectTree(app, target).checkAccess() }
            requireCurrent(request)
            keepGrantForSingleProject(target)
            updateDirectories(directories.copy(project = target, projectName = label))
        }
    }

    private fun requireCurrent(request: Long) {
        check(selection == request) { "目录选择已更新，请重试" }
    }

    private fun updateDirectories(next: Directories, discardApk: Boolean = next.project != uri, discardGrant: Boolean = false) {
        if (pinned != null) {
            directories = next
            if (discardApk) apk = null
            return
        }
        val unused = directories.grants().unusedAfter(next.grants()) - crossRegistry.registeredGrants()
        val releases = if (unused.isEmpty() || !discardGrant) emptyList()
        else resolver.persistedUriPermissions.filter { it.uri.treeGrant() in unused }
        val editor = prefs.edit().putString("tree", next.project?.toString()).putString("name", next.projectName)
            .putString("workspace_tree", next.workspace?.toString()).putString("workspace_name", next.workspaceName)
        if (discardApk) editor.remove("apk").remove("appId").remove("apkChange").remove("apkCustomSigning")
        editor.apply()
        directories = next
        if (discardApk) {
            apk = null
        }
        for (permission in releases) release(permission.uri, permission.modes())
    }

    /** Resume only the package tied to this task. Do not replace the user's current selection. */
    fun recoverArtifact(library: StudioLibrary, versionId: String, digest: String) {
        val task = requireNotNull(pinned)
        val version = library.list().singleOrNull {
            it.id == versionId && it.project == uri.toString() && it.change == task.changeId
        } ?: throw TaskHold(RunPhase.REVIEW, "本次 APK 归档不可用，请核对版本")
        val file = library.file(version, requireNotNull(version.apkPath))
        check(version.files[requireNotNull(version.apkPath)] == digest)
        val directory = File(app.filesDir, "project-apks").apply { mkdirs() }
        val target = directory.resolve(version.buildFile).canonicalFile
        check(target.parentFile == directory.canonicalFile && target.name.endsWith(".apk"))
        if (!target.exists()) {
            val tmp = File.createTempFile("resume-", ".tmp", directory)
            try {
                file.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                check(tmp.inputStream().studioHash() == digest && tmp.renameTo(target)) { "无法取回归档 APK" }
            } finally { tmp.delete() }
        }
        check(target.inputStream().studioHash() == digest) { "本次 APK 摘要已变更" }
        apk = ProjectApk(target, version.packageName, task.changeId,
            customSigning = version.apkPath == projectApkName(version.packageName, true))
    }

    fun rememberApk(new: ProjectApk?) {
        if (pinned != null) {
            apk = new
            if (owner?.uri == uri) owner?.rememberApk(new)
            return
        }
        val old = apk
        prefs.edit().putString("apk", new?.file?.name).putString("appId", new?.applicationId)
            .putString("apkChange", new?.changeId).putBoolean("apkCustomSigning", new?.customSigning == true).apply()
        apk = new
        if (old != null && old.file != new?.file && old.changeId != null &&
            StudioLibrary(File(app.filesDir, "library")).list().any { it.buildFile == old.file.name }) old.file.delete()
    }

    fun export(target: Uri, artifact: ProjectApk) {
        val stream = resolver.openOutputStream(target, "wt") ?: throw IOException("无法写入所选位置")
        stream.use { output -> artifact.file.inputStream().use { it.copyTo(output) } }
    }

    private fun restoreApk(): ProjectApk? {
        val name = prefs.getString("apk", null) ?: return null
        if (!name.matches(Regex("[a-fA-F0-9-]{36}\\.apk"))) return null
        val file = File(File(app.filesDir, "project-apks"), name)
        return if (file.isFile) prefs.getString("appId", null)?.let { ProjectApk(file, it, prefs.getString("apkChange", null), prefs.getBoolean("apkCustomSigning", false)) } else null
    }

    private fun UriPermission.modes(): Int =
        (if (isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)

    private fun release(uri: Uri, mode: Int) {
        try { resolver.releasePersistableUriPermission(uri, mode) } catch (_: SecurityException) { /* Grant already revoked. */ }
    }
}
