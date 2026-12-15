package dev.aah.apkpack

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import com.android.apksig.KeyConfig
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 跨模块传递签名材料的唯一形态：apk-pack 不依赖 engine-lab，
 * keystore 原文与两个口令都不越过这条边界，只传私钥与证书链。
 */
class ReleaseSigningKey(
    val alias: String,
    val privateKey: PrivateKey,
    val certificateChain: List<X509Certificate>,
) {
    val certificate: X509Certificate get() = certificateChain.first()

    /** 签名证书 SHA-256 指纹，小写十六进制。 */
    val sha256: String = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        .joinToString("") { "%02x".format(it) }

    override fun toString(): String = "ReleaseSigningKey(alias=$alias, sha256=$sha256)"
}

/** 签名方案只此一处：构建链与自检测试共用，改这里两边一起变。 */
internal fun ReleaseSigningKey.signerConfig(): ApkSigner.SignerConfig =
    ApkSigner.SignerConfig.Builder("AAH", KeyConfig.Jca(privateKey), certificateChain).build()

/** 签完必须自检：v2 与 v3 都要通过，且签名者唯一并正是这把密钥。 */
internal fun ApkVerifier.Result.checkSignedBy(key: ReleaseSigningKey) {
    check(isVerified && isVerifiedUsingV2Scheme && isVerifiedUsingV3Scheme &&
        signerCertificates.singleOrNull() == key.certificate) {
        "APK 签名校验失败\n${allErrors.joinToString("\n")}"
    }
}

internal class ApkSigning(private val app: Context) {
    fun assemble(
        resources: ApkResources,
        projectDex: List<File>,
        dependencyDex: List<File>,
        runtimeEntries: Map<String, File>,
        output: File,
        releaseKey: ReleaseSigningKey? = null,
    ): File {
        require(projectDex.isNotEmpty()) { "缺少项目 DEX" }
        val dex = projectDex + dependencyDex
        for (file in dex) check(file.length() >= 4 && DataInputStream(file.inputStream()).use { it.readInt() == dexMagic }) {
            "无效的 DEX 文件 ${file.name}"
        }
        val parent = checkNotNull(output.parentFile)
        check(parent.isDirectory || parent.mkdirs()) { "无法创建 APK 输出目录" }
        val signingDirectory = Files.createTempDirectory(parent.toPath(), "signing-").toFile()
        val unsigned = File(signingDirectory, "unsigned.apk")
        val signed = File(signingDirectory, "signed.apk")
        try {
            packageApk(resources.resourcesApk, dex, runtimeEntries, unsigned)
            val key = releaseKey ?: deviceSigningKey()
            ApkSigner.Builder(listOf(key.signerConfig()))
                .setInputApk(unsigned)
                .setOutputApk(signed)
                .setMinSdkVersion(resources.minSdk)
                .setV1SigningEnabled(false)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .setV4SigningEnabled(false)
                // APK installation requires resources.arsc to be stored and four-byte aligned.
                .setAlignmentPreserved(false)
                .setLibraryPageAlignmentBytes(16_384)
                .build()
                .sign()
            ApkVerifier.Builder(signed).setMinCheckedPlatformVersion(24).build().verify().checkSignedBy(key)
            @Suppress("DEPRECATION")
            val packageInfo = app.packageManager.getPackageArchiveInfo(signed.path, 0)
            check(packageInfo != null && packageInfo.packageName == resources.applicationId &&
                packageInfo.longVersionCode == resources.versionCode.toLong() &&
                packageInfo.applicationInfo?.minSdkVersion == resources.minSdk &&
                packageInfo.applicationInfo?.targetSdkVersion == resources.targetSdk) {
                "APK 清单校验失败，期望包名 ${resources.applicationId}"
            }
            Files.move(signed.toPath(), output.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            return output
        } finally {
            signingDirectory.deleteRecursively()
        }
    }

    private fun packageApk(resources: File, dex: List<File>, runtimeEntries: Map<String, File>, output: File) {
        val paths = mutableSetOf<String>()
        ZipOutputStream(output.outputStream().buffered()).use { apk ->
            fun add(entry: ZipEntry, input: InputStream) {
                require(validArchivePath(entry.name) && paths.add(entry.name)) { "重复或无效的 APK 文件 ${entry.name}" }
                apk.putNextEntry(entry)
                input.copyTo(apk)
                apk.closeEntry()
            }
            ZipFile(resources).use { archive ->
                check(archive.getEntry("AndroidManifest.xml") != null) { "资源 APK 缺少编译后的清单" }
                for (source in archive.entries().asSequence().filterNot { it.isDirectory }) {
                    val entry = newEntry(source.name)
                    if (source.method == ZipEntry.STORED) {
                        entry.method = ZipEntry.STORED
                        entry.size = source.size
                        entry.crc = source.crc
                    }
                    archive.getInputStream(source).use { input -> add(entry, input) }
                }
            }
            dex.forEachIndexed { index, file ->
                val name = if (index == 0) "classes.dex" else "classes${index + 1}.dex"
                file.inputStream().use { add(newEntry(name), it) }
            }
            for ((name, file) in runtimeEntries.toSortedMap()) {
                require(!name.matches(dexEntry) && name != "AndroidManifest.xml" && name != "resources.arsc" &&
                    !name.startsWith("res/")) { "SDK 运行文件占用 APK 保留路径 $name" }
                // The merged manifest enables native-library extraction by the package installer.
                file.inputStream().use { add(newEntry(name), it) }
            }
        }
    }

    private fun newEntry(name: String) = ZipEntry(name).apply { time = 0 }

    private fun deviceSigningKey(): ReleaseSigningKey = synchronized(keyLock) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(keyAlias)) {
            val spec = KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply { initialize(spec) }
                .generateKeyPair()
        }
        val entry = store.getEntry(keyAlias, null) as KeyStore.PrivateKeyEntry
        ReleaseSigningKey(keyAlias, entry.privateKey, listOf(entry.certificate as X509Certificate))
    }

    private companion object {
        const val keyAlias = "aah-generated-apk-v1"
        val keyLock = Any()
        const val dexMagic = 0x6465780a
        val dexEntry = Regex("classes(?:[0-9]+)?\\.dex")
    }
}
