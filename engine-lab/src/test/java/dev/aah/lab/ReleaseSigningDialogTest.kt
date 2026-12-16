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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseSigningDialogTest {
    @Test
    fun importingAValidKeystoreShowsAliasAndFingerprint() {
        val vault = MemoryVault()
        val session = session(vault)
        session.attach("release.p12", KeystoreFixture.pkcs12("release", "store-pass"))

        session.importKeyStore("store-pass".toCharArray(), "release")

        assertTrue(session.state.imported)
        assertEquals("release", session.state.alias)
        assertEquals(KeystoreFixture.sha256, session.state.sha256)
        assertNull(session.state.failure)
        assertFalse(session.state.attached)

        // 存储里确实落了一份可读回的身份，界面显示的就是它。
        session.refresh()
        assertEquals("release", session.state.alias)
        assertEquals(KeystoreFixture.sha256, session.state.sha256)
    }

    @Test
    fun everyFailureKeepsItsOwnStableMessage() {
        val vault = MemoryVault()
        val session = session(vault)

        session.attach("broken.bin", "not a keystore".toByteArray())
        session.importKeyStore("store-pass".toCharArray(), "release")
        assertEquals("无法解析该文件，请选择 PKCS12 格式的 keystore", session.state.failure)

        session.attach("release.p12", KeystoreFixture.pkcs12("release", "store-pass"))
        session.importKeyStore("wrong".toCharArray(), "release")
        assertEquals("keystore 密码错误", session.state.failure)

        session.attach("upload.jks", KeystoreFixture.jks("upload", "store-pass", "key-pass"))
        session.importKeyStore("store-pass".toCharArray(), "upload")
        assertEquals("不支持 JKS，请选择 PKCS12 格式的 keystore", session.state.failure)

        session.attach("release.p12", KeystoreFixture.pkcs12("release", "store-pass"))
        session.importKeyStore("store-pass".toCharArray(), "absent")
        assertEquals("keystore 中没有该别名", session.state.failure)

        session.attach("cert.p12", KeystoreFixture.certificateOnly("release", "store-pass"))
        session.importKeyStore("store-pass".toCharArray(), "release")
        assertEquals("该别名不含私钥或证书，无法用于签名", session.state.failure)

        // 任何失败都不留半份配置，界面也不会声称已导入。
        assertNull(vault.stored)
        assertFalse(session.state.imported)
    }

    @Test
    fun aFailedImportIsNeverRetriedAndKeepsTheSavedKey() {
        val vault = MemoryVault()
        val portal = CountingPortal(StoreReleaseSigning(ReleaseSigningStore(vault)))
        val session = ReleaseSigningSession(portal)
        session.attach("release.p12", KeystoreFixture.pkcs12("release", "store-pass"))
        session.importKeyStore("store-pass".toCharArray(), "release")
        assertEquals(1, portal.imports)

        session.attach("release.p12", KeystoreFixture.pkcs12("release", "store-pass"))
        session.importKeyStore("wrong".toCharArray(), "release")
        assertEquals(2, portal.imports)
        assertEquals("keystore 密码错误", session.state.failure)

        // 刷新只是读回已保存的身份，不会替用户再导入一次。
        session.refresh()
        assertEquals(2, portal.imports)
        assertEquals("release", session.state.alias)
        assertEquals(KeystoreFixture.sha256, session.state.sha256)
        assertNull(session.state.failure)
    }

    @Test
    fun clearingRemovesTheImportedKey() {
        val vault = MemoryVault()
        val session = session(vault)
        session.attach("release.p12", KeystoreFixture.pkcs12("release", "store-pass"))
        session.importKeyStore("store-pass".toCharArray(), "release")
        assertTrue(session.state.imported)

        session.clear()

        assertFalse(session.state.imported)
        assertNull(session.state.failure)
        // 清除是把配置覆盖成空状态而不是删条目：读回等同未导入，落盘不再有密钥材料。
        assertTrue(vault.stored!!.isEmpty())
        assertNull(ReleaseSigningStore(vault).identity())
        session.refresh()
        assertFalse(session.state.imported)
        assertNull(session.state.failure)
    }

    @Test
    fun theFormNeverCarriesPasswordsOrKeystoreBytes() {
        val vault = MemoryVault()
        val session = session(vault)
        val bytes = KeystoreFixture.pkcs12("release", "s3cr3t-store")
        val storePassword = "s3cr3t-store".toCharArray()
        session.attach("release.p12", bytes)

        session.importKeyStore(storePassword, "release")

        assertEquals(KeystoreFixture.sha256, session.state.sha256)
        // 原文与口令用完即清零，界面状态里只剩别名与指纹。
        assertTrue(bytes.all { it == 0.toByte() })
        assertTrue(storePassword.all { it == Char(0) })
        val printed = session.state.toString()
        assertFalse(printed.contains("s3cr3t-store"))
        assertFalse(printed.contains("PKCS12"))

        session.attach("release.p12", KeystoreFixture.pkcs12("release", "s3cr3t-store"))
        session.importKeyStore("wrong".toCharArray(), "release")
        assertEquals("keystore 密码错误", session.state.failure)
        assertFalse(session.state.toString().contains("s3cr3t-store"))
        assertFalse(session.state.toString().contains("wrong"))
    }

    @Test
    fun anUnreadableSavedConfigurationOffersClearInsteadOfDegrading() {
        val vault = MemoryVault()
        vault.write(buildJsonObject { put("keystore", JsonPrimitive("!!!not base64!!!")) })
        val session = session(vault)

        session.refresh()

        assertFalse(session.state.imported)
        assertTrue(session.state.unreadableSaved)
        assertEquals(unreadableSavedMessage, session.state.failure)

        session.clear()
        assertFalse(session.state.unreadableSaved)
        assertNull(session.state.failure)
        // 损坏的配置被覆盖成空状态后读回不再抛错，界面回到「未导入」而不是继续提示无法读取。
        assertTrue(vault.stored!!.isEmpty())
        session.refresh()
        assertFalse(session.state.unreadableSaved)
        assertFalse(session.state.imported)
        assertNull(session.state.failure)
    }

    @Test
    fun withoutAnImportedKeyTheFormReportsNothingImported() {
        val session = session(MemoryVault())

        session.refresh()

        assertFalse(session.state.imported)
        assertFalse(session.state.unreadableSaved)
        assertNull(session.state.failure)
    }

    @Test
    fun anUnreadableSelectionDropsTheFileAndSaysSo() {
        val session = session(MemoryVault())
        session.attach("release.p12", ByteArray(16))

        session.sourceUnavailable()

        assertFalse(session.state.attached)
        assertEquals(unreadableSourceMessage, session.state.failure)
    }

    @Test
    fun importingWithoutASelectedFileNeverReachesTheStore() {
        val vault = MemoryVault()
        val portal = CountingPortal(StoreReleaseSigning(ReleaseSigningStore(vault)))
        val session = ReleaseSigningSession(portal)

        session.importKeyStore("store-pass".toCharArray(), "release")

        assertEquals(0, portal.imports)
        assertEquals("请先选择 keystore 文件", session.state.failure)
        assertNull(vault.stored)
    }

    @Test
    fun disposingClearsTheSelectionAndRejectsLatePickerBytes() {
        val session = session(MemoryVault())
        val existing = ByteArray(3) { 1 }
        val late = ByteArray(3) { 2 }
        session.attach("first.p12", existing)
        session.close()
        session.attach("late.p12", late)
        assertTrue(existing.all { it == 0.toByte() })
        assertTrue(late.all { it == 0.toByte() })
        val password = "sample".toCharArray()
        session.importKeyStore(password, "example")
        assertTrue(password.all { it == Char(0) })
        assertFalse(session.state.imported)
    }

    private fun session(vault: MemoryVault) =
        ReleaseSigningSession(StoreReleaseSigning(ReleaseSigningStore(vault)))
}

/** 界面只通过这一层接触存储；计数用来证明失败后不会自动重试。 */
private class CountingPortal(private val delegate: ReleaseSigningPortal) : ReleaseSigningPortal {
    var imports = 0
        private set

    override fun identity(): SigningSummary? = delegate.identity()

    override fun importKeyStore(
        bytes: ByteArray, storePassword: CharArray, alias: String,
    ): SigningSummary {
        imports++
        return delegate.importKeyStore(bytes, storePassword, alias)
    }

    override fun clear() = delegate.clear()
}

private class MemoryVault : SigningVault {
    var stored: JsonObject? = null
        private set

    override fun read(): JsonObject? = stored

    override fun write(state: JsonObject) {
        stored = state
    }

    // 与 EncryptedSigningVault 一致：清除不留原配置内容，只覆盖成空状态。
    override fun clear() {
        stored = JsonObject(emptyMap())
    }
}

/** 测试用密钥材料：每次运行临时生成，不落到任何文件。 */
private object KeystoreFixture {
    val keyPair: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    val certificate: X509Certificate = selfSigned(keyPair)
    val sha256: String = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        .joinToString("") { "%02x".format(it) }

    fun pkcs12(alias: String, password: String): ByteArray = keystore("PKCS12", alias, password, password, true)

    fun jks(alias: String, storePassword: String, keyPassword: String): ByteArray =
        keystore("JKS", alias, storePassword, keyPassword, true)

    fun certificateOnly(alias: String, password: String): ByteArray =
        keystore("PKCS12", alias, password, password, false)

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
        val name = der(0x30, der(0x31, der(0x30, oidCommonName, tlv(0x0C, "aah-signing-ui-test".toByteArray()))))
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
