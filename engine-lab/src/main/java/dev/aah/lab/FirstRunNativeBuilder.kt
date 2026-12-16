package dev.aah.lab

import android.content.Context
import dev.aah.apkpack.DeviceApkBuilder
import dev.aah.lab.compiler.DeviceCompiler
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

private const val COMPOSE_ASSET_ROOT = "compose-sdk"
private const val PLATFORM_NAME = "android.jar"
private const val ZIP_ASSET_BYTE_LIMIT = 160L * 1024 * 1024
private const val MEMBER_BYTE_LIMIT = 64L * 1024 * 1024
private val sha256 = Regex("[0-9a-f]{64}")

/** Fixed native pathway for the freshly copied, byte-for-byte verified counter only. */
internal suspend fun buildNativeFirstRunCounter(
    app: Context,
    tree: AndroidProjectTree,
    checkAuthority: () -> Unit,
    capture: (SourceInput) -> Unit,
    beforePackage: (DeviceCompiler.Result?) -> Unit,
    onArtifact: (ProjectApk) -> Unit,
) = withContext(Dispatchers.IO) {
    val work = Files.createTempDirectory(app.cacheDir.toPath(), "android-first-counter-").toFile()
    var snapshot: ProjectBuildSnapshot? = null
    try {
        val prepared = runInterruptible {
            checkAuthority()
            tree.createBuildSnapshot(rejectSigningMaterial = true).also { snapshot = it }
        }
        runInterruptible { capture(firstRunCounterSnapshot(prepared.root)) }
        currentCoroutineContext().ensureActive()
        val androidJar = runInterruptible { readBundledCounterPlatform(app, work) }
        val module = prepared.root.resolve("app")
        val builder = DeviceApkBuilder(app)
        val resources = builder.prepare(module, work, androidJar, emptyList(),
            FIRST_RUN_COUNTER_PACKAGE, FIRST_RUN_COUNTER_PACKAGE, COUNTER_MIN_SDK, COUNTER_TARGET_SDK, 1, "1.0")
        val compilation = runInterruptible {
            DeviceCompiler(app).compileBundledCounter(module, work, androidJar, resources.generatedSources, COUNTER_MIN_SDK)
        }
        checkAuthority()
        beforePackage(compilation.tests)
        val output = builder.assemble(resources, compilation.dex, emptyList(), emptyMap(), work.resolve("counter-debug.apk"))
        check(output.isFile && output.length() > 0) { "没有输出原生计数器 APK" }
        runInterruptible {
            // Assignment stays in the same non-suspending block as the move so cancellation
            // cannot hide a private output from the outer sample's cleanup.
            checkAuthority()
            val published = File(app.filesDir, "project-apks").apply { mkdirs() }.resolve("${UUID.randomUUID()}.apk")
            Files.move(output.toPath(), published.toPath(), ATOMIC_MOVE)
            onArtifact(ProjectApk(published, FIRST_RUN_COUNTER_PACKAGE))
        }
    } finally {
        try { snapshot?.close() } finally { work.deleteRecursively() }
    }
}

internal const val COUNTER_MIN_SDK = 30
internal const val COUNTER_TARGET_SDK = 36

private fun readBundledCounterPlatform(context: Context, work: File): File {
    val assets = context.assets
    val version = assets.open("$COMPOSE_ASSET_ROOT/sdk.sha256").bufferedReader(Charsets.US_ASCII).use { it.readText().trim() }
    val pinned = assets.open("$COMPOSE_ASSET_ROOT/counter-platform.txt").bufferedReader(Charsets.US_ASCII).use {
        CounterPlatformMember.parse(it.readText().trim(), version)
    }
    return work.resolve(PLATFORM_NAME).also { platform ->
        assets.open("$COMPOSE_ASSET_ROOT/sdk.zip").use { copyCounterPlatformMember(it, pinned, platform) }
    }
}

internal data class CounterPlatformMember(
    val offset: Long, val zipBytes: Long, val uncompressedBytes: Long, val digest: String,
) {
    companion object {
        fun parse(value: String, archiveVersion: String): CounterPlatformMember {
            require(value.length <= 215)
            val fields = value.split(' ')
            require(fields.size == 5 && sha256.matches(archiveVersion) && fields[0] == archiveVersion && sha256.matches(fields[4])) {
                "原生样例的 Android 平台版本无效"
            }
            val offset = fields[1].toLongOrNull() ?: -1L
            val zipBytes = fields[2].toLongOrNull() ?: -1L
            val size = fields[3].toLongOrNull() ?: -1L
            require(offset in 0L..ZIP_ASSET_BYTE_LIMIT && zipBytes in 1L..MEMBER_BYTE_LIMIT &&
                offset <= ZIP_ASSET_BYTE_LIMIT - zipBytes && size in 1L..MEMBER_BYTE_LIMIT) {
                "原生样例的 Android 平台成员范围无效"
            }
            return CounterPlatformMember(offset, zipBytes, size, fields[4])
        }
    }
}

internal fun copyCounterPlatformMember(asset: InputStream, member: CounterPlatformMember, output: File) {
    var toSkip = member.offset
    while (toSkip > 0) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        // This seeks within the APK asset as raw ZIP bytes. Earlier Compose entries are not
        // passed to a ZIP inflater, even if the outer APK has to stream compressed asset bytes.
        val skipped = asset.skip(toSkip)
        check(skipped in 0L..toSkip) { "原生样例的 Android 平台偏移无效" }
        if (skipped > 0) toSkip -= skipped else {
            check(asset.read() >= 0) { "未读到原生样例的 Android 平台" }
            toSkip--
        }
    }
    val digest = MessageDigest.getInstance("SHA-256")
    ZipInputStream(CounterZipSlice(asset, member.zipBytes).buffered()).use { zip ->
        val entry = zip.nextEntry
        check(entry != null && entry.name == PLATFORM_NAME && !entry.isDirectory && entry.method == ZipEntry.DEFLATED &&
            entry.size == member.uncompressedBytes && entry.compressedSize in 1L..member.zipBytes) {
            "原生样例未找到指定的 Android 平台成员"
        }
        check(output.createNewFile()) { "无法创建 Android 平台临时文件" }
        try {
            output.outputStream().use { dest ->
                var total = 0L
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val n = zip.read(buffer)
                    if (n < 0) break
                    check(n > 0 && n <= member.uncompressedBytes - total) { "Android 平台数据超过已核定大小" }
                    digest.update(buffer, 0, n)
                    dest.write(buffer, 0, n)
                    total += n
                }
                check(total == member.uncompressedBytes) { "Android 平台数据不完整" }
            }
            zip.closeEntry() // ZipInputStream verifies the local entry CRC.
            check(digest.digest().joinToString("") { "%02x".format(it) } == member.digest) { "Android 平台 SHA-256 不符" }
            check(output.setReadOnly()) { "无法保护 Android 平台临时文件" }
        } catch (failure: Throwable) {
            output.delete()
            throw failure
        }
    }
}

private class CounterZipSlice(private val asset: InputStream, private var left: Long) : InputStream() {
    override fun read(): Int {
        if (left == 0L) return -1
        return asset.read().also { if (it >= 0) left-- }
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left == 0L) return -1
        return asset.read(bytes, offset, minOf(length.toLong(), left).toInt()).also { if (it > 0) left -= it }
    }
}
