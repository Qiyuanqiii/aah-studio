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
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class ProjectGrants(val project: String?, val workspace: String?) {
    val projectUsesWorkspace: Boolean
        get() = workspace != null && workspace == project

    fun unusedAfter(next: ProjectGrants): Set<String> =
        setOfNotNull(project, workspace) - setOfNotNull(next.project, next.workspace)
}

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
    // Directory removal supersedes any provider validation still in flight.
    private var selection = 0L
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
    val name: String get() = directories.projectName
    val workspaceUri: Uri? get() = directories.workspace
    val workspaceName: String get() = directories.workspaceName
    var apk: ProjectApk? by mutableStateOf<ProjectApk?>(if (pinned == null) restoreApk() else owner?.apk?.takeIf { owner.uri == uri })
        private set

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

    @MainThread fun forget() {
        selection++
        updateDirectories(directories.copy(project = null, projectName = ""), discardApk = true, discardGrant = true)
    }

    @MainThread fun forgetWorkspace() {
        selection++
        val withoutWorkspace = directories.copy(workspace = null, workspaceName = "")
        if (directories.grants().projectUsesWorkspace) {
            updateDirectories(withoutWorkspace.copy(project = null, projectName = ""), discardApk = true, discardGrant = true)
        } else {
            updateDirectories(withoutWorkspace, discardGrant = true)
        }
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
        val unused = directories.grants().unusedAfter(next.grants())
        val releases = if (unused.isEmpty() || !discardGrant) emptyList()
        else resolver.persistedUriPermissions.filter { it.uri.treeGrant() in unused }
        val editor = prefs.edit().putString("tree", next.project?.toString()).putString("name", next.projectName)
            .putString("workspace_tree", next.workspace?.toString()).putString("workspace_name", next.workspaceName)
        if (discardApk) editor.remove("apk").remove("appId").remove("apkChange")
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
        apk = ProjectApk(target, version.packageName, task.changeId)
    }

    fun rememberApk(new: ProjectApk?) {
        if (pinned != null) {
            apk = new
            if (owner?.uri == uri) owner?.rememberApk(new)
            return
        }
        val old = apk
        prefs.edit().putString("apk", new?.file?.name).putString("appId", new?.applicationId)
            .putString("apkChange", new?.changeId).apply()
        apk = new
        if (old != null && old.file != new?.file && old.changeId != null &&
            StudioLibrary(File(app.filesDir, "library")).list().any { it.buildFile == old.file.name }) old.file.delete()
    }

    fun installIntent(artifact: ProjectApk = requireNotNull(apk)): Intent {
        check(artifact.file.isFile) { "APK 已不可用，请重新构建" }
        val uri = FileProvider.getUriForFile(app, app.packageName + ".project-apks", artifact.file)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun export(target: Uri, artifact: ProjectApk) {
        val stream = resolver.openOutputStream(target, "wt") ?: throw IOException("无法写入所选位置")
        stream.use { output -> artifact.file.inputStream().use { it.copyTo(output) } }
    }

    private fun restoreApk(): ProjectApk? {
        val name = prefs.getString("apk", null) ?: return null
        if (!name.matches(Regex("[a-fA-F0-9-]{36}\\.apk"))) return null
        val file = File(File(app.filesDir, "project-apks"), name)
        return if (file.isFile) prefs.getString("appId", null)?.let { ProjectApk(file, it, prefs.getString("apkChange", null)) } else null
    }

    private fun UriPermission.modes(): Int =
        (if (isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)

    private fun release(uri: Uri, mode: Int) {
        try { resolver.releasePersistableUriPermission(uri, mode) } catch (_: SecurityException) { /* Grant already revoked. */ }
    }
}
