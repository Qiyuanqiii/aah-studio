package dev.aah.lab

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.errors.ConfigInvalidException
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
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
import java.net.URISyntaxException
import java.nio.file.Files

/** 推送失败的原因。调用方据此提示用户并停止，不得自动重试。 */
enum class GitPushError { NO_CREDENTIALS, NO_BRANCH, NO_UPSTREAM, UNSUPPORTED_REMOTE, REJECTED, TRANSPORT_FAILED, UNREADABLE }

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

/** 去掉地址里内嵌的账号密码。无法解析时返回占位文本，绝不回显原文。 */
internal fun redactGitUrl(url: String): String = try {
    URIish(url).let { it.setUser(null).setPass(null).toString() }
} catch (_: URISyntaxException) {
    "（无法解析的地址）"
}

/**
 * 只允许把当前分支推到它已配置的上游：源引用固定为 HEAD 指向的分支，目标引用取 branch.<name>.merge，
 * 所以这里没有强制、标签、删除分支或推其他分支的入口。远端地址里的账号密码在进入传输层之前就被去掉。
 */
internal fun resolveGitPushTarget(configText: String, head: String): GitPushTarget {
    val config = try {
        Config().apply { fromText(configText) }
    } catch (error: ConfigInvalidException) {
        throw ProjectAccessException("无法读取 Git 配置：${error.message.orEmpty()}", error)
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
    val remote = config.getString("branch", branch, "remote")?.takeIf { it.isNotBlank() && it != "." }
        ?: throw GitPushException(
            GitPushError.NO_UPSTREAM,
            "分支 $branch 没有配置上游 remote（branch.$branch.remote），无法推送；请先在外部 Git 客户端中设置上游",
        )
    val destination = config.getString("branch", branch, "merge")?.takeIf { it.isNotBlank() } ?: source
    if (!destination.startsWith("refs/heads/") || !Repository.isValidRefName(destination)) {
        throw GitPushException(GitPushError.NO_UPSTREAM, "分支 $branch 的上游 $destination 不是远端分支，无法推送")
    }
    val url = config.getString("remote", remote, "pushurl")?.takeIf { it.isNotBlank() }
        ?: config.getString("remote", remote, "url")?.takeIf { it.isNotBlank() }
        ?: throw GitPushException(GitPushError.NO_UPSTREAM, "remote $remote 没有配置地址，无法推送")
    val uri = try {
        URIish(url)
    } catch (_: URISyntaxException) {
        throw GitPushException(GitPushError.UNSUPPORTED_REMOTE, "remote $remote 的地址无法解析，当前只支持 HTTPS 推送")
    }
    val scheme = uri.scheme
    if (scheme == null || !scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) {
        throw GitPushException(
            GitPushError.UNSUPPORTED_REMOTE,
            "remote $remote 的地址 ${redactGitUrl(url)} 不是 HTTPS 地址，当前只支持通过 HTTPS 推送",
        )
    }
    return GitPushTarget(branch, remote, uri.setUser(null).setPass(null).toString(), destination)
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

    fun push(root: GitStatusEntry, credential: GitCredential?): ProjectGitPushResult {
        if (credential == null || credential.token.isEmpty()) {
            throw GitPushException(
                GitPushError.NO_CREDENTIALS,
                "尚未保存 Git 推送凭证，无法推送：请先在 AAH 中保存推送用户名与访问令牌，再调用 git_push。" +
                    "不会使用远端地址里内嵌的账号密码，也不会自动重试。",
            )
        }
        val git = children(root)[Constants.DOT_GIT]
            ?: throw ProjectAccessException("所选目录中没有可读取的 .git 目录")
        if (!git.directory) throw ProjectAccessException("此 Git 工作区使用外部 .git 元数据，请选择包含完整 .git 目录的项目")
        val metadata = children(git)
        val head = metadata[Constants.HEAD] ?: throw ProjectAccessException(".git 缺少 HEAD 文件")
        val configText = metadata["config"]?.let { readControlText(it, ".git/config") }.orEmpty()
        val target = resolveGitPushTarget(configText, readControlText(head, ".git/HEAD"))
        val snapshot = ProjectBuildSnapshot(Files.createTempDirectory(cacheDirectory.toPath(), "git-push-").toFile())
        return snapshot.use {
            val gitDir = snapshot.root.resolve(Constants.DOT_GIT).apply { mkdir() }
            val repository = try {
                prepareGitDirectory(git, metadata, gitDir, configText)
                // JGit's default system config discovery could launch a host git executable.
                FS.DETECTED.setGitSystemConfig(null)
                FileRepositoryBuilder().setGitDir(gitDir).setWorkTree(snapshot.root).setMustExist(true).build()
            } catch (error: UncheckedIOException) {
                throw error.cause ?: error
            } catch (error: ProjectAccessException) {
                throw error
            } catch (error: ConfigInvalidException) {
                throw ProjectAccessException("无法读取 Git 配置：${error.message.orEmpty()}", error)
            } catch (error: IOException) {
                throw ProjectAccessException("无法读取完整的 Git 仓库：${error.message.orEmpty()}", error)
            }
            repository.use { send(it, target, credential) }
        }
    }

    private fun send(repository: Repository, target: GitPushTarget, credential: GitCredential): ProjectGitPushResult {
        val commit = repository.resolve("refs/heads/${target.branch}")
            ?: throw GitPushException(GitPushError.NO_BRANCH, "分支 ${target.branch} 还没有任何提交，无法推送")
        // 只有这一个 refspec：当前分支到它已配置的上游，不强制、不推标签、不删除引用、不推其他分支。
        repository.config.setString("remote", target.remote, "url", target.url)
        val update = try {
            Git.wrap(repository).push()
                .setRemote(target.remote)
                .setRefSpecs(RefSpec("refs/heads/${target.branch}:${target.destination}"))
                .setForce(false)
                .setCredentialsProvider(UsernamePasswordCredentialsProvider(credential.username, credential.token))
                .setTimeout(PUSH_TIMEOUT_SECONDS)
                .call()
                .firstOrNull()?.remoteUpdates?.firstOrNull()
                ?: throw GitPushException(GitPushError.TRANSPORT_FAILED, "远端 ${target.url} 没有返回推送结果，不会自动重试")
        } catch (error: GitPushException) {
            throw error
        } catch (error: Exception) {
            throw GitPushException(
                GitPushError.TRANSPORT_FAILED,
                "无法推送到 ${target.url}：${withoutToken(error.message.orEmpty(), credential)}。不会自动重试。",
                error,
            )
        }
        val status = update.status
        if (status != RemoteRefUpdate.Status.OK && status != RemoteRefUpdate.Status.UP_TO_DATE) {
            val detail = withoutToken(update.message.orEmpty(), credential)
            throw GitPushException(
                if (status.name.startsWith("REJECTED")) GitPushError.REJECTED else GitPushError.TRANSPORT_FAILED,
                "远端没有接受 ${target.branch} → ${target.destination}（$status）${if (detail.isBlank()) "" else "：$detail"}。" +
                    "不会强制推送，也不会自动重试；请在外部 Git 客户端中核对远端状态后再决定是否重新推送。",
            )
        }
        return ProjectGitPushResult(target.branch, target.remote, target.url, target.destination, commit.name, status.name)
    }

    /** 推送只需要对象与引用：工作区、索引和忽略规则都不参与，远端地址由调用方显式给出。 */
    private fun prepareGitDirectory(git: GitStatusEntry, metadata: Map<String, GitStatusEntry>, target: File, configText: String) {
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

        /** 远端回显的文本可能带出令牌；写进异常消息前先抹掉。 */
        fun withoutToken(text: String, credential: GitCredential): String {
            val token = String(credential.token)
            return if (token.isEmpty()) text else text.replace(token, "***")
        }
    }
}
