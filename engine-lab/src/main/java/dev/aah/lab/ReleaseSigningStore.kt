package dev.aah.lab

import android.content.Context
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.UnrecoverableKeyException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.json.JSONObject

/** 导入失败的原因。调用方据此提示用户并停止，不得自动重试。 */
enum class SigningKeyError { UNREADABLE, UNSUPPORTED_FORMAT, STORE_PASSWORD, KEY_PASSWORD, ALIAS_MISSING, NOT_PRIVATE_KEY }

class SigningKeyException(val error: SigningKeyError, message: String) : Exception(message)

/**
 * 交给构建链的签名身份。keystore 原文与口令都留在存储里，
 * 因此日志、工具回执与作品库即使拿到本对象也带不出密钥材料。
 */
class SigningIdentity internal constructor(
    val alias: String,
    val privateKey: PrivateKey,
    val certificateChain: List<X509Certificate>,
    internal val revision: String,
    internal val sourceSize: Long,
    internal val sourceSha256: String,
) {
    val certificate: X509Certificate get() = certificateChain.first()

    /** 签名证书 SHA-256 指纹，小写十六进制。 */
    val sha256: String = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        .joinToString("") { "%02x".format(it) }

    override fun toString(): String = "SigningIdentity(alias=$alias, sha256=$sha256)"
}

internal data class SigningSelection(
    val alias: String, val sha256: String, val revision: String, val sourceSize: Long, val sourceSha256: String,
)
internal fun SigningIdentity.selection() = SigningSelection(alias, sha256, revision, sourceSize, sourceSha256)
internal fun SigningIdentity.requireSelection(approved: SigningSelection): SigningIdentity =
    also { check(it.selection() == approved) { "签名密钥已变更，请重新确认签名" } }

/** 密文落盘接缝：实现必须保证写入内容是密文。 */
internal interface SigningVault {
    fun read(): JsonObject?
    fun write(state: JsonObject)
    fun clear()
}

class ReleaseSigningStore internal constructor(private val vault: SigningVault) {

    constructor(context: Context) : this(EncryptedSigningVault(context))

    /** 仅由密钥设置和明确的自有签名操作读取；普通调试构建不会访问存储。 */
    fun identity(): SigningIdentity? = synchronized(configurationLock) {
        val record = try {
            // clear() 留的是空状态，读到它等同于未导入。
            val state = vault.read() ?: return@synchronized null
            if (state.isEmpty()) return@synchronized null
            state.record()
        } catch (_: Exception) {
            throw SigningKeyException(SigningKeyError.UNREADABLE, "已保存的签名配置无法读取，请重新导入")
        }
        try { record.identity() } finally { record.release() }
    }

    /** 先完整校验再落盘：任何失败都不留半份配置。 */
    fun importKeyStore(
        bytes: ByteArray,
        storePassword: CharArray,
        alias: String,
    ): SigningIdentity = synchronized(configurationLock) {
        if (alias.isBlank() || alias.length > 80 || alias.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) {
            throw SigningKeyException(SigningKeyError.ALIAS_MISSING, "请输入可见的签名别名")
        }
        val record = SigningRecord(bytes, storePassword, alias, UUID.randomUUID().toString())
        val identity = record.identity()
        vault.write(record.encode())
        identity
    }

    /** A replacement/clear cannot slip between the final selection check and the archive commit. */
    internal fun publishIfCurrent(approved: SigningSelection, publish: () -> Unit) = synchronized(configurationLock) {
        checkNotNull(identity()) { "签名密钥已清除，请重新导入后构建" }.requireSelection(approved)
        publish()
    }

    /** 清除已保存的签名配置，幂等：未导入、已清除或已损坏时都不报错，之后 identity() 回到 null。 */
    fun clear() = synchronized(configurationLock) { vault.clear() }

    private companion object { val configurationLock = Any() }
}

private class EncryptedSigningVault(context: Context) : SigningVault {
    private val encrypted =
        EncryptedStudioSettings(context, "encrypted_release_signing", "dev.aah.release_signing.v1")

    override fun read(): JsonObject? = encrypted.load()?.let { Json.parseToJsonElement(it.toString()).jsonObject }

    override fun write(state: JsonObject) = encrypted.save(JSONObject(state.toString()))

    // 与读写同走一个 EncryptedStudioSettings：偏好名或别名变更后清除仍与读取落在同一处，不会静默失效。
    override fun clear() = encrypted.save(JSONObject())
}

private class SigningRecord(
    val bytes: ByteArray,
    val storePassword: CharArray,
    val alias: String,
    val revision: String,
) {
    fun identity(): SigningIdentity {
        if (bytes.startsWithJks()) {
            throw SigningKeyException(SigningKeyError.UNSUPPORTED_FORMAT, "不支持 JKS，请使用 PKCS12")
        }
        if (bytes.firstOrNull() != 0x30.toByte()) {
            throw SigningKeyException(SigningKeyError.UNREADABLE, "无法解析 PKCS12 文件")
        }
        val store = try {
            KeyStore.getInstance("PKCS12", signingPkcs12Provider).apply {
                ByteArrayInputStream(bytes).use { load(it, storePassword) }
            }
        } catch (failure: Exception) {
            val error = if (failure.wrongPassword()) SigningKeyError.STORE_PASSWORD else SigningKeyError.UNREADABLE
            val message = if (error == SigningKeyError.STORE_PASSWORD) "keystore 密码错误" else "无法解析 keystore 文件"
            throw SigningKeyException(error, message)
        }
        if (!store.containsAlias(alias)) {
            throw SigningKeyException(SigningKeyError.ALIAS_MISSING, "keystore 中没有此别名")
        }
        val key = try {
            store.getKey(alias, storePassword)
        } catch (_: UnrecoverableKeyException) {
            throw SigningKeyException(SigningKeyError.KEY_PASSWORD, "请使用容器和私钥口令一致的 PKCS12")
        }
        if (key !is PrivateKey) throw SigningKeyException(SigningKeyError.NOT_PRIVATE_KEY, "该别名不含私钥")
        val chain = store.getCertificateChain(alias)?.filterIsInstance<X509Certificate>().orEmpty()
        if (chain.isEmpty()) throw SigningKeyException(SigningKeyError.NOT_PRIVATE_KEY, "该别名没有签名证书")
        return SigningIdentity(alias, key, chain, revision, bytes.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
    }

    fun release() {
        bytes.fill(0)
        storePassword.fill(Char(0))
    }
}

private fun SigningRecord.encode(): JsonObject = buildJsonObject {
    put("keystore", JsonPrimitive(Base64.getEncoder().encodeToString(bytes)))
    put("storePassword", JsonPrimitive(storePassword.sealed()))
    put("alias", JsonPrimitive(alias))
    put("revision", JsonPrimitive(revision))
}

private fun JsonObject.record(): SigningRecord {
    val encodedPassword = getValue("storePassword").jsonPrimitive.content
    // Affected only pre-merge trial builds. Do not reinterpret a separately password-protected key.
    check(this["keyPassword"]?.jsonPrimitive?.content?.let { it == encodedPassword } != false)
    val alias = getValue("alias").jsonPrimitive.content
    val revision = this["revision"]?.jsonPrimitive?.content ?: "legacy"
    val bytes = Base64.getDecoder().decode(getValue("keystore").jsonPrimitive.content)
    return try { SigningRecord(bytes, encodedPassword.unsealed(), alias, revision) }
    catch (error: Exception) { bytes.fill(0); throw error }
}

private fun CharArray.sealed(): String {
    val bytes = concatToString().toByteArray(Charsets.UTF_8)
    return try { Base64.getEncoder().encodeToString(bytes) } finally { bytes.fill(0) }
}

private fun String.unsealed(): CharArray {
    val bytes = Base64.getDecoder().decode(this)
    return try { String(bytes, Charsets.UTF_8).toCharArray() } finally { bytes.fill(0) }
}

// Android 11's stock PKCS12 provider lacks the PBKDF2 support needed by ordinary desktop
// exports. Passing a private provider instance leaves the rest of the app's crypto unchanged.
private val signingPkcs12Provider by lazy { BouncyCastleProvider() }

private val jksMagic = byteArrayOf(0xFE.toByte(), 0xED.toByte(), 0xFE.toByte(), 0xED.toByte())

// Some desktop providers silently fall back from PKCS12 to JKS. Android need not support JKS.
private fun ByteArray.startsWithJks(): Boolean =
    size >= jksMagic.size && jksMagic.indices.all { this[it] == jksMagic[it] }

// 各家实现对密码错误没有统一异常，只认两类明确信号：解密失败的原因链，或消息里的 password。
private fun Throwable.wrongPassword(): Boolean = generateSequence(this) { it.cause }
    .any { it is UnrecoverableKeyException || it.message?.contains("password", ignoreCase = true) == true }
