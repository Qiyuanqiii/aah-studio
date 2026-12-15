package dev.aah.lab

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 构建链这一侧的接入：读出已导入的自有密钥、交给 apk-pack、并在回执里标注签名身份。 */
class ReleaseBuildSigningTest {
    @Test
    fun withoutAnImportedKeyTheBuildChainKeepsTheDeviceKey() {
        assertNull(ReleaseSigningStore(BuildSealedVault()).identity().toReleaseSigningKey())
    }

    @Test
    fun anImportedKeyReachesThePackerWithTheSameIdentity() {
        val identity = importedIdentity()
        val key = identity.toReleaseSigningKey()!!
        assertEquals("release", key.alias)
        assertEquals(identity.sha256, key.sha256)
        assertEquals(BuildSigningFixture.sha256(), key.sha256)
        assertEquals(listOf(BuildSigningFixture.certificate), key.certificateChain)
        assertEquals(BuildSigningFixture.certificate, key.certificate)
        assertTrue(key.privateKey.encoded.contentEquals(BuildSigningFixture.keyPair.private.encoded))
    }

    @Test
    fun theReceiptMarksTheSigningIdentityWithTheCertificateFingerprint() {
        val note = releaseSigningNote(importedIdentity().sha256)
        assertTrue(note.contains(BuildSigningFixture.sha256()))
        assertTrue(note.contains("SHA-256"))
    }

    @Test
    fun theReceiptCarriesNoKeyMaterial() {
        val key = importedIdentity().toReleaseSigningKey()!!
        val reported = "${releaseSigningNote(key.sha256)}\n$key"
        val base64 = Base64.getEncoder()
        assertFalse(reported.contains(BuildSigningFixture.password))
        assertFalse(reported.contains(base64.encodeToString(BuildSigningFixture.keyPair.private.encoded)))
        assertFalse(reported.contains(base64.encodeToString(BuildSigningFixture.pkcs12("release", BuildSigningFixture.password))))
    }

    @Test
    fun anUnreadableSavedConfigurationFailsTheBuildInsteadOfFallingBack() {
        val vault = BuildSealedVault()
        vault.write(buildJsonObject { put("keystore", JsonPrimitive("!!!not base64!!!")) })
        try {
            ReleaseSigningStore(vault).identity()
            fail("已保存但读不出的配置必须让构建失败，不能退回设备密钥")
        } catch (failure: SigningKeyException) {
            assertEquals(SigningKeyError.UNREADABLE, failure.error)
        }
    }

    private fun importedIdentity(): SigningIdentity = ReleaseSigningStore(BuildSealedVault()).importKeyStore(
        BuildSigningFixture.pkcs12("release", BuildSigningFixture.password),
        BuildSigningFixture.password.toCharArray(), "release", BuildSigningFixture.password.toCharArray(),
    )
}

/** 与 EncryptedStudioSettings 同形态的密文落盘替身：AES-GCM 主密钥，iv 与密文一起存成 Base64。 */
private class BuildSealedVault : SigningVault {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private var sealed: String? = null

    override fun read(): JsonObject? = sealed?.let { stored ->
        val raw = Base64.getDecoder().decode(stored)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, 12))
        }
        Json.parseToJsonElement(String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)).jsonObject
    }

    override fun write(state: JsonObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        sealed = Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(state.toString().toByteArray(Charsets.UTF_8)))
    }

    // 与 EncryptedSigningVault 一致：清除不留任何原配置内容，只覆盖成空状态。
    override fun clear() = write(JsonObject(emptyMap()))
}

/** 测试用密钥材料：每次运行临时生成，不落到任何文件。 */
private object BuildSigningFixture {
    const val password = "release-pass"
    val keyPair: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    val certificate: X509Certificate = selfSigned(keyPair)

    fun pkcs12(alias: String, password: String): ByteArray {
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setKeyEntry(alias, keyPair.private, password.toCharArray(), arrayOf(certificate))
        return ByteArrayOutputStream().also { store.store(it, password.toCharArray()) }.toByteArray()
    }

    fun sha256(): String = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        .joinToString("") { "%02x".format(it) }

    private fun selfSigned(pair: KeyPair): X509Certificate {
        val name = der(0x30, der(0x31, der(0x30, oidCommonName, tlv(0x0C, "aah-test".toByteArray()))))
        val algorithm = der(0x30, oidSha256WithRsa, byteArrayOf(0x05, 0x00))
        val validity = der(0x30, tlv(0x17, "250101000000Z".toByteArray()), tlv(0x17, "350101000000Z".toByteArray()))
        val body = der(0x30, tlv(0x02, byteArrayOf(0x01)), algorithm, name, validity, name, pair.public.encoded)
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(pair.private)
            update(body)
            sign()
        }
        val encoded = der(0x30, body, algorithm, tlv(0x03, byteArrayOf(0x00) + signature))
        return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate
    }
}

private val oidCommonName = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
private val oidSha256WithRsa =
    byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)

private fun der(tag: Int, vararg parts: ByteArray): ByteArray =
    tlv(tag, parts.fold(ByteArray(0)) { acc, part -> acc + part })

private fun tlv(tag: Int, content: ByteArray): ByteArray {
    val size = content.size
    val length = when {
        size < 0x80 -> byteArrayOf(size.toByte())
        size < 0x100 -> byteArrayOf(0x81.toByte(), size.toByte())
        else -> byteArrayOf(0x82.toByte(), (size shr 8).toByte(), size.toByte())
    }
    return byteArrayOf(tag.toByte()) + length + content
}
