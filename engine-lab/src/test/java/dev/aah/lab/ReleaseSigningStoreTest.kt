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
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ReleaseSigningStoreTest {
    @Test
    fun importedPkcs12SurvivesSealedStorageWithTheSameIdentity() {
        val vault = SealedVault()
        val imported = ReleaseSigningStore(vault).importKeyStore(
            SigningFixture.pkcs12("release", "store-pass"), "store-pass".toCharArray(), "release", "store-pass".toCharArray(),
        )
        assertEquals(64, imported.sha256.length)
        assertEquals(SigningFixture.sha256(), imported.sha256)

        val reopened = ReleaseSigningStore(vault).identity()!!
        assertEquals("release", reopened.alias)
        assertEquals(imported.sha256, reopened.sha256)
        assertEquals(1, reopened.certificateChain.size)
        assertEquals(SigningFixture.certificate, reopened.certificate)
        assertTrue(reopened.privateKey.encoded.contentEquals(SigningFixture.keyPair.private.encoded))
    }

    @Test
    fun jksWithItsOwnKeyPasswordImports() {
        val identity = ReleaseSigningStore(SealedVault()).importKeyStore(
            SigningFixture.jks("upload", "store-pass", "key-pass"), "store-pass".toCharArray(), "upload", "key-pass".toCharArray(),
        )
        assertEquals(SigningFixture.sha256(), identity.sha256)
    }

    @Test
    fun sealedStorageHoldsNoPlaintextMaterial() {
        val vault = SealedVault()
        ReleaseSigningStore(vault).importKeyStore(
            SigningFixture.pkcs12("release", "store-pass"), "store-pass".toCharArray(), "release", "store-pass".toCharArray(),
        )
        val stored = String(Base64.getDecoder().decode(vault.sealed!!), Charsets.ISO_8859_1)
        assertFalse(stored.contains("store-pass"))
        assertFalse(stored.contains("release"))
        assertFalse(stored.contains("PKCS12"))
    }

    @Test
    fun withoutAnImportedKeyThereIsNoIdentity() {
        assertNull(ReleaseSigningStore(SealedVault()).identity())
    }

    @Test
    fun garbageBytesReportUnreadableAndStoreNothing() {
        val vault = SealedVault()
        for (bytes in listOf(ByteArray(0), byteArrayOf(1, 2, 3, 4, 5), "not a keystore".toByteArray())) {
            val failure = importFailure(vault, bytes, "store-pass".toCharArray(), "release", "store-pass".toCharArray())
            assertEquals(SigningKeyError.UNREADABLE, failure.error)
        }
        assertNull(vault.sealed)
    }

    @Test
    fun aKeystoreHeaderWithABrokenBodyReportsUnreadable() {
        val broken = SigningFixture.jksMagic + ByteArray(16) { 0x41 }
        val failure = importFailure(SealedVault(), broken, "store-pass".toCharArray(), "release", "store-pass".toCharArray())
        assertEquals(SigningKeyError.UNREADABLE, failure.error)
    }

    @Test
    fun aWrongStorePasswordReportsPasswordError() {
        val bytes = listOf(
            SigningFixture.pkcs12("release", "store-pass"),
            SigningFixture.jks("release", "store-pass", "store-pass"),
        )
        for (keystore in bytes) {
            val failure = importFailure(SealedVault(), keystore, "wrong".toCharArray(), "release", "store-pass".toCharArray())
            assertEquals(SigningKeyError.STORE_PASSWORD, failure.error)
        }
    }

    @Test
    fun aMissingAliasReportsAliasMissing() {
        val failure = importFailure(
            SealedVault(), SigningFixture.pkcs12("release", "store-pass"),
            "store-pass".toCharArray(), "absent", "store-pass".toCharArray(),
        )
        assertEquals(SigningKeyError.ALIAS_MISSING, failure.error)
    }

    @Test
    fun aWrongKeyPasswordReportsKeyPassword() {
        val failure = importFailure(
            SealedVault(), SigningFixture.jks("upload", "store-pass", "key-pass"),
            "store-pass".toCharArray(), "upload", "wrong".toCharArray(),
        )
        assertEquals(SigningKeyError.KEY_PASSWORD, failure.error)
    }

    @Test
    fun aCertificateOnlyAliasReportsNoPrivateKey() {
        val failure = importFailure(
            SealedVault(), SigningFixture.certificateOnly("release", "store-pass"),
            "store-pass".toCharArray(), "release", "store-pass".toCharArray(),
        )
        assertEquals(SigningKeyError.NOT_PRIVATE_KEY, failure.error)
    }

    @Test
    fun anUnreadableSavedConfigurationNeverDegradesSilently() {
        val vault = SealedVault()
        vault.write(buildJsonObject { put("keystore", JsonPrimitive("!!!not base64!!!")) })
        try {
            ReleaseSigningStore(vault).identity()
            fail("读取损坏的配置应当抛错")
        } catch (failure: SigningKeyException) {
            assertEquals(SigningKeyError.UNREADABLE, failure.error)
        }
    }

    @Test
    fun identityAndFailuresNeverCarrySecretMaterial() {
        val identity = ReleaseSigningStore(SealedVault()).importKeyStore(
            SigningFixture.pkcs12("release", "store-pass"), "store-pass".toCharArray(), "release", "store-pass".toCharArray(),
        )
        val printed = identity.toString()
        assertTrue(printed.contains(identity.sha256))
        assertFalse(printed.contains("store-pass"))

        val failure = importFailure(
            SealedVault(), SigningFixture.pkcs12("release", "store-pass"),
            "wrong".toCharArray(), "release", "wrong".toCharArray(),
        )
        assertFalse(failure.message.orEmpty().contains("wrong"))
    }

    @Test
    fun clearingDropsTheSavedIdentityAndItsMaterial() {
        val vault = SealedVault()
        val store = ReleaseSigningStore(vault)
        store.importKeyStore(
            SigningFixture.pkcs12("release", "store-pass"), "store-pass".toCharArray(), "release", "store-pass".toCharArray(),
        )
        assertNotNull(store.identity())

        store.clear()

        assertNull(store.identity())
        assertNull(ReleaseSigningStore(vault).identity())
        val stored = String(Base64.getDecoder().decode(vault.sealed!!), Charsets.ISO_8859_1)
        assertFalse(stored.contains("store-pass"))
        assertFalse(stored.contains("release"))
    }

    @Test
    fun clearingTwiceOrWithoutAnImportNeverFails() {
        val store = ReleaseSigningStore(SealedVault())
        store.clear()
        store.clear()
        assertNull(store.identity())

        val imported = ReleaseSigningStore(SealedVault())
        imported.importKeyStore(
            SigningFixture.pkcs12("release", "store-pass"), "store-pass".toCharArray(), "release", "store-pass".toCharArray(),
        )
        imported.clear()
        imported.clear()
        assertNull(imported.identity())
    }

    @Test
    fun clearingAnUnreadableConfigurationAlsoRecovers() {
        val vault = SealedVault()
        vault.write(buildJsonObject { put("keystore", JsonPrimitive("!!!not base64!!!")) })

        ReleaseSigningStore(vault).clear()

        assertNull(ReleaseSigningStore(vault).identity())
    }

    @Test
    fun clearingLeavesOtherEncryptedSettingsAlone() {
        val signing = SealedVault()
        val modelSettings = SealedVault()
        modelSettings.write(buildJsonObject { put("key", JsonPrimitive("model-key")) })
        ReleaseSigningStore(signing).importKeyStore(
            SigningFixture.pkcs12("release", "store-pass"), "store-pass".toCharArray(), "release", "store-pass".toCharArray(),
        )

        ReleaseSigningStore(signing).clear()

        assertNull(ReleaseSigningStore(signing).identity())
        assertEquals("model-key", modelSettings.read()?.getValue("key")?.jsonPrimitive?.content)
    }

    @Test
    fun importingAgainAfterClearingWorks() {
        val vault = SealedVault()
        val store = ReleaseSigningStore(vault)
        store.importKeyStore(
            SigningFixture.pkcs12("release", "store-pass"), "store-pass".toCharArray(), "release", "store-pass".toCharArray(),
        )
        store.clear()

        val reimported = store.importKeyStore(
            SigningFixture.jks("upload", "store-pass", "key-pass"), "store-pass".toCharArray(), "upload", "key-pass".toCharArray(),
        )
        assertEquals(SigningFixture.sha256(), reimported.sha256)

        val reopened = ReleaseSigningStore(vault).identity()!!
        assertEquals("upload", reopened.alias)
        assertEquals(SigningFixture.sha256(), reopened.sha256)
        assertTrue(reopened.privateKey.encoded.contentEquals(SigningFixture.keyPair.private.encoded))
    }

    private fun importFailure(
        vault: SigningVault,
        bytes: ByteArray,
        storePassword: CharArray,
        alias: String,
        keyPassword: CharArray,
    ): SigningKeyException {
        try {
            ReleaseSigningStore(vault).importKeyStore(bytes, storePassword, alias, keyPassword)
        } catch (failure: SigningKeyException) {
            return failure
        }
        throw AssertionError("导入应当失败")
    }
}

/** 与 EncryptedStudioSettings 同形态的密文落盘替身：AES-GCM 主密钥，iv 与密文一起存成 Base64。 */
private class SealedVault : SigningVault {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    var sealed: String? = null
        private set

    override fun read(): JsonObject? = sealed?.let { stored ->
        val raw = Base64.getDecoder().decode(stored)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, 12))
        }
        Json.parseToJsonElement(String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)).jsonObject
    }

    override fun write(state: JsonObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val data = cipher.doFinal(state.toString().toByteArray(Charsets.UTF_8))
        sealed = Base64.getEncoder().encodeToString(cipher.iv + data)
    }

    // 与 EncryptedSigningVault 一致：清除不留任何原配置内容，只覆盖成空状态。
    override fun clear() = write(JsonObject(emptyMap()))
}

/** 测试用密钥材料：每次运行临时生成，不落到任何文件。 */
private object SigningFixture {
    val keyPair: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    val certificate: X509Certificate = selfSigned(keyPair)
    val jksMagic = byteArrayOf(0xFE.toByte(), 0xED.toByte(), 0xFE.toByte(), 0xED.toByte())

    fun pkcs12(alias: String, password: String): ByteArray = keystore("PKCS12", alias, password, password, true)

    fun jks(alias: String, storePassword: String, keyPassword: String): ByteArray =
        keystore("JKS", alias, storePassword, keyPassword, true)

    fun certificateOnly(alias: String, password: String): ByteArray =
        keystore("PKCS12", alias, password, password, false)

    fun sha256(): String = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        .joinToString("") { "%02x".format(it) }

    private fun keystore(type: String, alias: String, storePassword: String, keyPassword: String, withKey: Boolean): ByteArray {
        val store = KeyStore.getInstance(type).apply { load(null, null) }
        if (withKey) {
            store.setKeyEntry(alias, keyPair.private, keyPassword.toCharArray(), arrayOf(certificate))
        } else {
            store.setCertificateEntry(alias, certificate)
        }
        val out = ByteArrayOutputStream()
        store.store(out, storePassword.toCharArray())
        return out.toByteArray()
    }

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
