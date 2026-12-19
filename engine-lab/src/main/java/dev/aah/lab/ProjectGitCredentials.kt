package dev.aah.lab

import android.content.Context
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject

/**
 * 交给传输层的推送凭证。令牌只在内存里以 CharArray 存在，
 * 因此日志、工具回执与作品库即使拿到本对象也带不出密钥材料。
 */
class GitCredential internal constructor(val repository: String, val username: String, val token: CharArray) {
    override fun toString(): String = "GitCredential(***)"
}

/** 密文落盘接缝：实现必须保证写入内容是密文。 */
internal interface GitCredentialsVault {
    fun read(): JsonObject?
    fun write(state: JsonObject)
    fun clear()
}

class ProjectGitCredentials internal constructor(private val vault: GitCredentialsVault) {

    constructor(context: Context) : this(EncryptedGitCredentialsVault(context))

    /** 先完整校验再落盘：任何失败都不留半份配置。 */
    fun save(repository: String, username: String, token: CharArray) {
        val url = requireNotNull(gitRepositoryUrl(repository.trim())) { "请填写不含账号、密码或查询参数的 HTTPS 仓库地址" }
        require(username.isNotBlank() && username.length <= MAX_USERNAME_CHARS && ':' !in username &&
            username.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) {
            "Git 推送用户名须为 1 至 $MAX_USERNAME_CHARS 个字符的非空文本"
        }
        require(token.isNotEmpty() && token.size <= MAX_TOKEN_CHARS && token.none { it.isISOControl() || it.isWhitespace() }) {
            "Git 推送令牌须为 1 至 $MAX_TOKEN_CHARS 个字符且不含空白字符"
        }
        vault.write(buildJsonObject {
            put("repository", JsonPrimitive(url))
            put("username", JsonPrimitive(username.trim()))
            put("token", JsonPrimitive(Base64.getEncoder().encodeToString(String(token).toByteArray(Charsets.UTF_8))))
        })
    }

    /** 未保存凭证时返回 null；已保存的配置无法读取时抛错而不静默降级。 */
    fun load(): GitCredential? {
        val state = try {
            // clear() 留的是空状态，读到它等同于未保存。
            val stored = vault.read() ?: return null
            if (stored.isEmpty()) return null
            stored
        } catch (_: Exception) {
            throw GitPushException(GitPushError.UNREADABLE, "已保存的 Git 推送凭证无法读取，请重新保存")
        }
        return try {
            // Credentials written before repository binding must be saved again by the owner.
            GitCredential(
                requireNotNull(gitRepositoryUrl(state.getValue("repository").jsonPrimitive.content)),
                state.getValue("username").jsonPrimitive.content,
                String(Base64.getDecoder().decode(state.getValue("token").jsonPrimitive.content), Charsets.UTF_8).toCharArray(),
            )
        } catch (_: Exception) {
            throw GitPushException(GitPushError.UNREADABLE, "已保存的 Git 推送凭证无法读取，请重新保存")
        }
    }

    /** 清除已保存的凭证，幂等：未保存、已清除或已损坏时都不报错，之后 load() 回到 null。 */
    fun clear() = vault.clear()

    private companion object {
        const val MAX_USERNAME_CHARS = 100
        const val MAX_TOKEN_CHARS = 4096
    }
}

private class EncryptedGitCredentialsVault(context: Context) : GitCredentialsVault {
    private val encrypted =
        EncryptedStudioSettings(context, "encrypted_git_credentials", "dev.aah.git_credentials.v1")

    override fun read(): JsonObject? = encrypted.load()?.let { Json.parseToJsonElement(it.toString()).jsonObject }

    override fun write(state: JsonObject) = encrypted.save(JSONObject(state.toString()))

    // 与读写同走一个 EncryptedStudioSettings：偏好名或别名变更后清除仍与读取落在同一处，不会静默失效。
    override fun clear() = encrypted.save(JSONObject())
}
