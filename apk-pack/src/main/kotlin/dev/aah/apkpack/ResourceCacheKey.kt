package dev.aah.apkpack

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

internal data class ResourceTools(
    val abi: String,
    val sdkRevision: String,
    val runtimeRevision: String,
    val aapt2: String,
    val libraries: String,
    val mergerJars: Map<String, String>,
    val compileArguments: List<String>,
)

/** Link and manifest options belong to the per-project steps, never to this image. */
internal fun resourceCacheKey(archives: List<File>, tools: ResourceTools): String {
    val hash = ResourceDigest()
    hash.add("aah-apk-resources-v1")
    hash.add(tools.abi)
    hash.add(tools.sdkRevision)
    hash.add(tools.runtimeRevision)
    hash.add(tools.aapt2)
    hash.add(tools.libraries)
    hash.add(tools.compileArguments.size.toString())
    tools.compileArguments.forEach(hash::add)
    hash.add(tools.mergerJars.size.toString())
    for ((name, digest) in tools.mergerJars) {
        hash.add(name)
        hash.add(digest)
    }
    for (archive in archives) {
        hash.add(archive.name)
        hash.addFile(archive)
    }
    return hash.finish()
}

internal class ResourceDigest {
    private val digest = MessageDigest.getInstance("SHA-256")
    private val buffer = ByteArray(64 * 1024)

    fun addFile(file: File) = add(file.inputStream().use { it.resourceSha256(buffer) })

    fun add(value: String) {
        val bytes = value.toByteArray()
        digest.update(bytes.size.toString().toByteArray())
        digest.update(0.toByte())
        digest.update(bytes)
    }

    fun finish(): String = digest.digest().toHexString()
}

internal fun InputStream.resourceSha256(buffer: ByteArray = ByteArray(64 * 1024)): String {
    val digest = MessageDigest.getInstance("SHA-256")
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val count = read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
    }
    return digest.digest().toHexString()
}
