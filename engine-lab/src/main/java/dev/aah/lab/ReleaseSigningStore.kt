package dev.aah.lab

import android.content.Context
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.UnrecoverableKeyException
import java.security.cert.X509Certificate
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject

/** 导入失败的原因。调用方据此提示用户并停止，不得自动重试。 */
enum class SigningKeyError { UNREADABLE, STORE_PASSWORD, KEY_PASSWORD, ALIAS_MISSING, NOT_PRIVATE_KEY }

class SigningKeyException(val error: SigningKeyError, message: String) : Exception(message)

/**
 * 交给构建链的签名身份。keystore 原文与两个密码都留在存储里，
 * 因此日志、工具回执与作品库即使拿到本对象也带不出密钥材料。
 */
class SigningIdentity internal constructor(
    val alias: String,
    val privateKey: PrivateKey,
    val certificateChain: List<X509Certificate>,
) {
    val certificate: X509Certificate get() = certificateChain.first()

    /** 签名证书 SHA-256 指纹，小写十六进制。 */
    val sha256: String = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        .joinToString("") { "%02x".format(it) }

    override fun toString(): String = "SigningIdentity(alias=$alias, sha256=$sha256)"
}

/** 密文落盘接缝：实现必须保证写入内容是密文。 */
internal interface SigningVault {
    fun read(): JsonObject?
    fun write(state: JsonObject)
    fun clear()
}

class ReleaseSigningStore internal constructor(private val vault: SigningVault) {

    constructor(context: Context) : this(EncryptedSigningVault(context))

    /** 未导入自有密钥时返回 null，构建链沿用设备内自生成密钥；已保存的配置无法读取时抛错而不静默降级。 */
    fun identity(): SigningIdentity? {
        val record = try {
            // clear() 留的是空状态，读到它等同于未导入。
            val state = vault.read() ?: return null
            if (state.isEmpty()) return null
            state.record()
        } catch (_: Exception) {
            throw SigningKeyException(SigningKeyError.UNREADABLE, "已保存的签名配置无法读取，请重新导入")
        }
        return record.identity()
    }

    /** 先完整校验再落盘：任何失败都不留半份配置。 */
    fun importKeyStore(
        bytes: ByteArray,
        storePassword: CharArray,
        alias: String,
        keyPassword: CharArray,
    ): SigningIdentity {
        val record = SigningRecord(bytes, storePassword, alias, keyPassword)
        val identity = record.identity()
        vault.write(record.encode())
        return identity
    }

    /** 清除已保存的签名配置，幂等：未导入、已清除或已损坏时都不报错，之后 identity() 回到 null。 */
    fun clear() = vault.clear()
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
    val keyPassword: CharArray,
) {
    fun identity(): SigningIdentity {
        val type = keystoreType(bytes)
            ?: throw SigningKeyException(SigningKeyError.UNREADABLE, "无法解析 keystore 文件，仅支持 JKS 与 PKCS12")
        val store = KeyStore.getInstance(type)
        try {
            ByteArrayInputStream(bytes).use { store.load(it, storePassword) }
        } catch (failure: Exception) {
            val error = if (failure.wrongPassword()) SigningKeyError.STORE_PASSWORD else SigningKeyError.UNREADABLE
            val message = if (error == SigningKeyError.STORE_PASSWORD) "keystore 密码错误" else "无法解析 keystore 文件"
            throw SigningKeyException(error, message)
        }
        if (!store.containsAlias(alias)) {
            throw SigningKeyException(SigningKeyError.ALIAS_MISSING, "keystore 中没有别名 $alias")
        }
        val key = try {
            store.getKey(alias, keyPassword)
        } catch (_: UnrecoverableKeyException) {
            throw SigningKeyException(SigningKeyError.KEY_PASSWORD, "别名 $alias 的密钥密码错误")
        }
        if (key !is PrivateKey) throw SigningKeyException(SigningKeyError.NOT_PRIVATE_KEY, "别名 $alias 不含私钥")
        val chain = store.getCertificateChain(alias)?.filterIsInstance<X509Certificate>().orEmpty()
        if (chain.isEmpty()) throw SigningKeyException(SigningKeyError.NOT_PRIVATE_KEY, "别名 $alias 没有证书")
        return SigningIdentity(alias, key, chain)
    }
}

private fun SigningRecord.encode(): JsonObject = buildJsonObject {
    put("keystore", JsonPrimitive(Base64.getEncoder().encodeToString(bytes)))
    put("storePassword", JsonPrimitive(storePassword.sealed()))
    put("alias", JsonPrimitive(alias))
    put("keyPassword", JsonPrimitive(keyPassword.sealed()))
}

private fun JsonObject.record(): SigningRecord = SigningRecord(
    Base64.getDecoder().decode(getValue("keystore").jsonPrimitive.content),
    getValue("storePassword").jsonPrimitive.content.unsealed(),
    getValue("alias").jsonPrimitive.content,
    getValue("keyPassword").jsonPrimitive.content.unsealed(),
)

private fun CharArray.sealed(): String =
    Base64.getEncoder().encodeToString(concatToString().toByteArray(Charsets.UTF_8))

private fun String.unsealed(): CharArray = String(Base64.getDecoder().decode(this), Charsets.UTF_8).toCharArray()

private val jksMagic = byteArrayOf(0xFE.toByte(), 0xED.toByte(), 0xFE.toByte(), 0xED.toByte())

// 按文件头判定格式并只加载一次：失败要么是文件问题要么是密码问题，不靠换类型重试碰运气。
private fun keystoreType(bytes: ByteArray): String? = when {
    bytes.size >= jksMagic.size && bytes.copyOfRange(0, jksMagic.size).contentEquals(jksMagic) -> "JKS"
    bytes.firstOrNull() == 0x30.toByte() -> "PKCS12"
    else -> null
}

// 各家实现对密码错误没有统一异常，只认两类明确信号：解密失败的原因链，或消息里的 password。
private fun Throwable.wrongPassword(): Boolean = generateSequence(this) { it.cause }
    .any { it is UnrecoverableKeyException || it.message?.contains("password", ignoreCase = true) == true }
