package dev.aah.apkpack

import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 构建链接入自有密钥后的签名行为。assemble 本身要 Context 与包管理器，
 * 这里用与生产同一份 signerConfig 与 checkSignedBy 固定签名方案与自检条件。
 */
class ReleaseSigningTest {
    @Test
    fun anImportedKeySignsAnApkThatVerifiesAgainstThatKey() {
        val key = SigningFixture.key()
        val signed = sign(key)
        ApkVerifier.Builder(signed).setMinCheckedPlatformVersion(24).build().verify().checkSignedBy(key)
    }

    @Test
    fun theFingerprintIsTheSha256OfTheLeafCertificate() {
        val key = SigningFixture.key()
        assertEquals(2, key.certificateChain.size)
        assertEquals(SigningFixture.leafCertificate, key.certificate)
        assertEquals(sha256(SigningFixture.leafCertificate), key.sha256)
        assertEquals(64, key.sha256.length)
        assertTrue(key.sha256.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun theKeyPrintsOnlyItsAliasAndFingerprint() {
        val key = SigningFixture.key()
        val printed = key.toString()
        assertTrue(printed.contains("release"))
        assertTrue(printed.contains(key.sha256))
        assertFalse(printed.contains(SigningFixture.password))
    }

    @Test
    fun aSignedApkCarriesNoKeyMaterial() {
        val key = SigningFixture.key()
        val bytes = sign(key).readBytes()
        assertFalse(bytes.contains(SigningFixture.leaf.private.encoded))
        assertFalse(bytes.contains(SigningFixture.issuer.private.encoded))
        assertFalse(bytes.contains(SigningFixture.password.toByteArray()))
        // The certificate is public and must stay in the APK so the installer can verify the signature.
        assertTrue(bytes.contains(SigningFixture.leafCertificate.encoded))
    }

    private fun sign(key: ReleaseSigningKey): File {
        val unsigned = File.createTempFile("unsigned-", ".apk").apply { deleteOnExit() }
        ZipOutputStream(unsigned.outputStream()).use { zip ->
            for (name in listOf("AndroidManifest.xml", "classes.dex")) {
                zip.putNextEntry(ZipEntry(name))
                zip.write("aah".toByteArray())
                zip.closeEntry()
            }
        }
        val signed = File.createTempFile("signed-", ".apk").apply { deleteOnExit() }
        ApkSigner.Builder(listOf(key.signerConfig()))
            .setInputApk(unsigned)
            .setOutputApk(signed)
            .setMinSdkVersion(30)
            .setV1SigningEnabled(false)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .setV4SigningEnabled(false)
            .setAlignmentPreserved(false)
            .setLibraryPageAlignmentBytes(16_384)
            .build()
            .sign()
        return signed
    }
}

/** 测试用密钥材料：每次运行临时生成，不落到任何文件。 */
private object SigningFixture {
    const val password = "release-pass"
    val issuer: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    val leaf: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val issuerName = name("aah-test-ca")
    val issuerCertificate = certificate(issuerName, issuerName, issuer.public, issuer.private)
    val leafCertificate = certificate(name("aah-test-release"), issuerName, leaf.public, issuer.private)

    fun key() = ReleaseSigningKey("release", leaf.private, listOf(leafCertificate, issuerCertificate))
}

private fun sha256(certificate: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }

private fun ByteArray.contains(needle: ByteArray): Boolean {
    if (needle.isEmpty() || needle.size > size) return false
    return (0..size - needle.size).any { at -> needle.indices.all { index -> this[at + index] == needle[index] } }
}

private val oidCommonName = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
private val oidSha256WithRsa =
    byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)

private fun name(commonName: String): ByteArray =
    der(0x30, der(0x31, der(0x30, oidCommonName, tlv(0x0C, commonName.toByteArray()))))

private fun certificate(subject: ByteArray, issuer: ByteArray, publicKey: PublicKey, signingKey: PrivateKey): X509Certificate {
    val algorithm = der(0x30, oidSha256WithRsa, byteArrayOf(0x05, 0x00))
    val validity = der(0x30, tlv(0x17, "250101000000Z".toByteArray()), tlv(0x17, "350101000000Z".toByteArray()))
    val body = der(0x30, tlv(0x02, byteArrayOf(0x01)), algorithm, issuer, validity, subject, publicKey.encoded)
    val signature = Signature.getInstance("SHA256withRSA").run {
        initSign(signingKey)
        update(body)
        sign()
    }
    val encoded = der(0x30, body, algorithm, tlv(0x03, byteArrayOf(0x00) + signature))
    return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate
}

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
