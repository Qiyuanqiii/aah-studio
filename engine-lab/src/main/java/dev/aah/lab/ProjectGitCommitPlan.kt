package dev.aah.lab

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class GitCommitRequest(val message: String, val authorName: String, val authorEmail: String) {
    val digest = studioDigest(listOf(message, authorName, authorEmail).joinToString("\u0000"))

    companion object {
        fun from(args: JsonObject): GitCommitRequest {
            fun field(name: String) = (args[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Git 提交缺少 $name")
            return GitCommitRequest(field("message"), field("author_name"), field("author_email"))
        }
    }
}

internal enum class GitCommitSource { STAGED, WORKTREE }
internal enum class GitCommitChange(val label: String) { ADD("新增"), MODIFY("修改"), DELETE("删除") }

/** Both alternatives describe the change relative to HEAD, not relative to each other. */
internal data class GitCommitFile(
    val path: String,
    val staged: GitCommitChange?,
    val working: GitCommitChange?,
    val worktreeHash: String?,
    val untracked: Boolean,
    val unstaged: Boolean,
    val excluded: Boolean,
    val worktreeUnavailable: String? = null,
) {
    val preferred get() = if (staged != null) GitCommitSource.STAGED else GitCommitSource.WORKTREE
}

internal data class GitCommitSnapshot(
    val repository: String,
    val branch: String,
    val head: String?,
    val metadata: String,
    val request: String,
    val files: List<GitCommitFile>,
)

/** Only the local dialog can return this prompt's nonce and a source per reviewed file. */
internal class GitCommitPlan(val snapshot: GitCommitSnapshot) {
    private val nonce = UUID.randomUUID().toString()
    private val answered = AtomicBoolean()
    val files get() = snapshot.files

    fun choice(selection: Map<String, GitCommitSource>): String = buildString {
        append(nonce)
        var count = 0
        for (file in files) append(when (selection[file.path]) {
            GitCommitSource.STAGED -> { count++; 'S' }
            GitCommitSource.WORKTREE -> { count++; 'W' }
            null -> '-'
        })
        if (count != selection.size) throw ToolApprovalDenied("提交范围包含未审阅的路径，请重新确认")
    }

    fun select(choice: String?): GitCommitApproval {
        fun invalid(): Nothing = throw ToolApprovalDenied("Git 提交范围无效或已过期，请重新确认")
        if (choice == null || !choice.startsWith(nonce) || choice.length != nonce.length + files.size) invalid()
        val selected = buildMap {
            for ((index, file) in files.withIndex()) {
                val source = when (choice[nonce.length + index]) {
                    '-' -> continue
                    'S' -> if (file.staged != null) GitCommitSource.STAGED else invalid()
                    'W' -> if (file.working != null) GitCommitSource.WORKTREE else invalid()
                    else -> invalid()
                }
                if (file.excluded) invalid()
                put(file.path, source)
            }
        }
        if (selected.isEmpty() || !answered.compareAndSet(false, true)) invalid()
        return GitCommitApproval(snapshot, selected)
    }

    fun approval(project: String, args: JsonObject, show: (String) -> String): StudioApprovalPrompt {
        if (GitCommitRequest.from(args).digest != snapshot.request) throw ToolApprovalDenied("Git 提交参数已变化，请重新确认")
        fun visible(text: String) = buildString {
            for (ch in show(text)) {
                if (ch.isISOControl() || Character.getType(ch) == Character.FORMAT.toInt())
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                else append(ch)
            }
        }
        val branch = if (snapshot.branch.startsWith("refs/heads/"))
            "分支  " + visible(snapshot.branch.removePrefix("refs/heads/")) else "分离的 HEAD"
        return StudioApprovalPrompt(
            "选择 Git 提交内容",
            "仅在本地提交所选版本。未选文件保留原暂存状态，推送需另行确认。",
            listOf("工程  $project", branch, "HEAD  ${snapshot.head ?: "首次提交"}") +
                gitCommitApprovalDetails(args, ::visible),
            gitCommit = GitCommitReview(this, files.map { visible(it.path) }),
        )
    }
}

internal class GitCommitReview(val plan: GitCommitPlan, val paths: List<String>) {
    val staged = plan.files.filter { !it.excluded && it.staged != null }.associate { it.path to GitCommitSource.STAGED }
    val available = plan.files.count { !it.excluded }
}

internal class GitCommitApproval(
    val snapshot: GitCommitSnapshot,
    val selected: Map<String, GitCommitSource>,
) {
    private val used = AtomicBoolean()

    // Durable duplicate detection excludes the transient UI nonce and contains no raw paths or identity.
    val operationId = studioDigest(buildString {
        append("git_commit\u0000").append(snapshot.repository).append(snapshot.metadata).append(snapshot.request)
        append('\u0000').append(snapshot.branch).append('\u0000').append(snapshot.head)
        for (file in snapshot.files) {
            append('\u0000').append(file.path).append('\u0000').append(file.worktreeHash)
            append('/').append(selected[file.path]?.name)
        }
    })

    fun consume() {
        if (!used.compareAndSet(false, true)) throw ToolApprovalDenied("本次 Git 提交确认已使用，请重新确认")
    }
}
