package dev.aah.lab

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.errors.ConfigInvalidException
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.CredentialItem
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.eclipse.jgit.util.FS
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.UncheckedIOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files

/** 推送失败的原因。调用方据此提示用户并停止，不得自动重试。 */
enum class GitPushError { NO_CREDENTIALS, WRONG_REPOSITORY, CHANGED, NO_BRANCH, NO_UPSTREAM, UNSUPPORTED_REMOTE, REJECTED, TRANSPORT_FAILED, UNREADABLE }

class GitPushException(val error: GitPushError, message: String, cause: Throwable? = null) : Exception(message, cause)

internal data class ProjectGitPushResult(
    val branch: String,
    val remote: String,
    val url: String,
    val destination: String,
    val commit: String,
    val status: String,
)

/** 当前分支与它的上游。url 已经去掉内嵌的账号密码，可以写进回执与日志。 */
internal data class GitPushTarget(val branch: String, val remote: String, val url: String, val destination: String)

/** Immutable, non-secret details for a single approval, including the exact object to send. */
internal data class GitPushPlan(val target: GitPushTarget, val commit: String, val username: String) {
    val operationId get() = studioDigest(listOf("git_push", target.url, target.branch, target.destination, commit).joinToString("\u0000"))
}

private fun String.visibleGitField() = none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }

/** Keep path case and port significant. Only remotes may contain embedded user info, which is discarded. */
internal fun gitRepositoryUrl(raw: String, fromRemote: Boolean = false): String? {
    val uri = try { URI(raw) } catch (_: URISyntaxException) { return null }
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() ||
        !fromRemote && uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
        uri.port != -1 && uri.port !in 1..65535 || !raw.visibleGitField()
    ) return null
    val path = uri.rawPath.orEmpty().removeSuffix("/")
    // Refuse ambiguous encodings so JGit and HTTP use the same repository path.
    if (path.isEmpty() || path != uri.path.removeSuffix("/") ||
        path.drop(1).split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
    val port = uri.port.takeUnless { it == -1 || it == 443 }?.let { ":$it" }.orEmpty()
    return "https://" + uri.host.lowercase() + port + path
}

internal class RepositoryCredentials(private val credential: GitCredential) :
    UsernamePasswordCredentialsProvider(credential.username, credential.token) {
    override fun get(uri: URIish, vararg items: CredentialItem): Boolean =
        gitRepositoryUrl(uri.toPrivateString()) == credential.repository && super.get(uri, *items)
}

/**
 * 只允许把当前分支推到它已配置的上游：源引用固定为 HEAD 指向的分支，目标引用取 branch.<name>.merge，
 * 所以这里没有强制、标签、删除分支或推其他分支的入口。远端地址里的账号密码在进入传输层之前就被去掉。
 */
internal fun resolveGitPushTarget(configText: String, head: String): GitPushTarget {
    val config = try {
        Config().apply { fromText(configText) }
    } catch (error: ConfigInvalidException) {
        throw ProjectAccessException("无法读取 Git 配置", error)
    }
    val reference = head.removePrefix("\uFEFF").trim()
    if (!reference.startsWith("ref: ")) {
        throw GitPushException(GitPushError.NO_BRANCH, "当前处于分离的 HEAD，无法确定要推送的分支；请先在外部 Git 客户端中检出分支")
    }
    val source = reference.removePrefix("ref: ").trim()
    if (!source.startsWith("refs/heads/") || !Repository.isValidRefName(source)) {
        throw GitPushException(GitPushError.NO_BRANCH, "HEAD 指向 $source，不是本地分支，无法推送")
    }
    val branch = source.removePrefix("refs/heads/")
    fun upstreamError(): Nothing = throw GitPushException(GitPushError.NO_UPSTREAM,
        "请在 Git 客户端中为当前分支配置唯一的上游仓库和目标分支")
    val remote = config.getStringList("branch", branch, "remote").singleOrNull()
        ?.takeIf { it.isNotBlank() && it != "." && it.visibleGitField() && Repository.isValidRefName("refs/remotes/$it/HEAD") }
        ?: upstreamError()
    val destination = config.getStringList("branch", branch, "merge").singleOrNull() ?: upstreamError()
    if (!branch.visibleGitField() || !destination.visibleGitField() ||
        !destination.startsWith("refs/heads/") || !Repository.isValidRefName(destination)) upstreamError()
    val pushUrls = config.getStringList("remote", remote, "pushurl")
    val urls = if (pushUrls.isEmpty()) config.getStringList("remote", remote, "url") else pushUrls
    val url = urls.singleOrNull()?.takeIf { it.isNotBlank() } ?: upstreamError()
    val repository = gitRepositoryUrl(url, fromRemote = true)
        ?: throw GitPushException(GitPushError.UNSUPPORTED_REMOTE, "请使用不含查询参数或片段的 HTTPS 仓库地址")
    return GitPushTarget(branch, remote, repository, destination)
}

/** Sends the current branch from a private copy of .git; nothing is written back and nothing is retried. */
internal class ProjectGitPush(
    private val cacheDirectory: File,
    private val list: (GitStatusEntry) -> List<GitStatusEntry>,
    private val open: (GitStatusEntry) -> InputStream,
    private val checkCancelled: () -> Unit,
) {
    private var remainingBytes = 512L * 1024 * 1024
    private var remainingEntries = 100_000

    fun plan(root: GitStatusEntry, credential: GitCredential?): GitPushPlan =
        withSnapshot(root, credential, includeObjects = false) { _, plan, _ -> plan }

    fun push(root: GitStatusEntry, credential: GitCredential?, approved: GitPushPlan): ProjectGitPushResult =
        withSnapshot(root, credential, includeObjects = true) { repository, current, auth ->
            if (current != approved) throw GitPushException(GitPushError.CHANGED, "审批后仓库、分支、提交或账号已变更，请重新确认")
            checkCancelled()
            send(repository, current, auth)
        }

    private fun <T> withSnapshot(
        root: GitStatusEntry, credential: GitCredential?, includeObjects: Boolean,
        block: (Repository, GitPushPlan, GitCredential) -> T,
    ): T {
        if (credential == null || credential.token.isEmpty()) {
            throw GitPushException(GitPushError.NO_CREDENTIALS, "请先在设置中保存此仓库的 Git 推送凭证")
        }
        val git = children(root)[Constants.DOT_GIT]
            ?: throw ProjectAccessException("所选目录中没有可读取的 .git 目录")
        if (!git.directory) throw ProjectAccessException("此 Git 工作区使用外部 .git 元数据，请选择包含完整 .git 目录的项目")
        val metadata = children(git)
        val head = metadata[Constants.HEAD] ?: throw ProjectAccessException(".git 缺少 HEAD 文件")
        val configText = metadata["config"]?.let { readControlText(it, ".git/config") }.orEmpty()
        val target = resolveGitPushTarget(configText, readControlText(head, ".git/HEAD"))
        if (credential.repository != target.url)
            throw GitPushException(GitPushError.WRONG_REPOSITORY, "仓库地址与凭证绑定的地址不一致，请核对 Git 推送设置")
        val snapshot = ProjectBuildSnapshot(Files.createTempDirectory(cacheDirectory.toPath(), "git-push-").toFile())
        return snapshot.use {
            val gitDir = snapshot.root.resolve(Constants.DOT_GIT).apply { mkdir() }
            val repository = try {
                prepareGitDirectory(git, metadata, gitDir, configText, includeObjects)
                // JGit's default system config discovery could launch a host git executable.
                FS.DETECTED.setGitSystemConfig(null)
                FileRepositoryBuilder().setGitDir(gitDir).setWorkTree(snapshot.root).setMustExist(true).build()
            } catch (error: UncheckedIOException) {
                throw error.cause ?: error
            } catch (error: ProjectAccessException) {
                throw error
            } catch (error: ConfigInvalidException) {
                throw ProjectAccessException("无法读取 Git 配置", error)
            } catch (error: IOException) {
                throw ProjectAccessException("无法读取完整的 Git 仓库：${error.message.orEmpty()}", error)
            }
            repository.use {
                val ref = it.exactRef(Constants.HEAD)
                if (ref?.target?.name != "refs/heads/${target.branch}" || ref.target.isSymbolic)
                    throw GitPushException(GitPushError.CHANGED, "当前分支已变更或含间接引用，请先核对 HEAD")
                val commit = ref.objectId?.name
                    ?: throw GitPushException(GitPushError.NO_BRANCH, "分支 ${target.branch} 还没有任何提交，无法推送")
                block(it, GitPushPlan(target, commit, credential.username), credential)
            }
        }
    }

    private fun send(repository: Repository, plan: GitPushPlan, credential: GitCredential): ProjectGitPushResult {
        val (target, commit) = plan
        // The snapshot has no inherited project remotes or push refspecs. Never follow a redirect to another endpoint.
        repository.config.setBoolean("http", null, "followRedirects", false)
        repository.config.setBoolean("http", null, "sslVerify", true)
        repository.config.setString("remote", target.remote, "url", target.url)
        val provider = RepositoryCredentials(credential)
        val update = try {
            Git.wrap(repository).push()
                .setRemote(target.remote)
                .setRefSpecs(RefSpec("refs/heads/${target.branch}:${target.destination}"))
                .setForce(false)
                .setCredentialsProvider(provider)
                .setTimeout(PUSH_TIMEOUT_SECONDS)
                .call()
                .singleOrNull()?.remoteUpdates?.singleOrNull()
                ?: throw GitPushException(GitPushError.TRANSPORT_FAILED, "远端没有返回唯一的推送结果，请核对远端分支")
        } catch (error: GitPushException) {
            throw error
        } catch (_: Exception) {
            // Server error bodies and transport exception messages are not trusted display text.
            throw GitPushException(GitPushError.TRANSPORT_FAILED, "无法确认推送结果，请核对远端分支")
        } finally {
            provider.clear()
        }
        val status = update.status
        if (status != RemoteRefUpdate.Status.OK && status != RemoteRefUpdate.Status.UP_TO_DATE) {
            throw GitPushException(
                if (status.name.startsWith("REJECTED")) GitPushError.REJECTED else GitPushError.TRANSPORT_FAILED,
                "远端未接受 ${target.branch} → ${target.destination}（$status），请核对远端分支",
            )
        }
        return ProjectGitPushResult(target.branch, target.remote, target.url, target.destination, commit, status.name)
    }

    /** 推送只需要对象与引用：工作区、索引和忽略规则都不参与，远端地址由调用方显式给出。 */
    private fun prepareGitDirectory(
        git: GitStatusEntry, metadata: Map<String, GitStatusEntry>, target: File, configText: String, includeObjects: Boolean,
    ) {
        if (metadata.keys.any { it in setOf("commondir", "reftable", "config.worktree") }) {
            throw ProjectAccessException("此 Git 工作区使用当前文件提供程序无法核实的引用或共享元数据格式")
        }
        val config = Config().apply { fromText(configText) }
        val objectFormat = config.getString("extensions", null, "objectFormat")
        if (config.getInt("core", "repositoryFormatVersion", 0) > 1 ||
            (objectFormat != null && objectFormat != "sha1") || config.getString("extensions", null, "refStorage") != null
        ) {
            throw ProjectAccessException("此 Git 仓库使用当前无法读取的对象或引用格式")
        }
        val safeConfig = Config()
        safeConfig.setBoolean("core", null, "logAllRefUpdates", false)
        target.resolve("config").writeText(safeConfig.toText())

        copyReference(git, metadata.getValue(Constants.HEAD), Constants.HEAD, target, mutableSetOf())
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        for (name in listOf("packed-refs", "shallow")) metadata[name]?.let { copy(it, target.resolve(name), ".git/$name", buffer) }

        val objects = metadata["objects"] ?: throw ProjectAccessException(".git 缺少对象目录")
        target.resolve("objects").mkdir()
        target.resolve("refs").mkdir()
        // Preview reads loose and packed refs only. Copy objects once, after explicit approval.
        if (!includeObjects) return
        val objectDirectories = children(objects)
        objectDirectories["info"]?.let { info ->
            if ("alternates" in children(info)) throw ProjectAccessException("Git 对象存放在所选目录之外")
        }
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
        val value = readControlText(document, ".git/$path").trim()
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

    private fun readControlText(document: GitStatusEntry, path: String): String = stream(document, path).use {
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

    private companion object {
        const val PUSH_TIMEOUT_SECONDS = 60
        val LOOSE_DIRECTORY = Regex("[a-f0-9]{2}")
        val LOOSE_NAME = Regex("[a-f0-9]{38}")
        val PACK_NAME = Regex("pack-[a-f0-9]{40}\\.(pack|idx)")

        fun safeName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." &&
            '/' !in name && '\\' !in name && ':' !in name && '\u0000' !in name
    }
}
