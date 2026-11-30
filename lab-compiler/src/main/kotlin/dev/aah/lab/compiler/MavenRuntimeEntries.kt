package dev.aah.lab.compiler

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipFile

private const val MAX_RESOURCE_BYTES = 64L * 1024 * 1024
private const val SERVICES = "META-INF/services/"
private val dexEntry = Regex("classes(?:[0-9]+)?\\.dex")

internal fun prepareMavenRuntimeEntries(jars: List<File>, sdk: ComposeSdk, directory: File): Map<String, File> {
    if (jars.isEmpty()) return emptyMap()
    check(directory.mkdir())
    val classes = mutableMapOf<String, File>()
    val resources = linkedMapOf<String, File>()
    var bytesRemaining = MAX_RESOURCE_BYTES
    for (jar in jars) {
        ZipFile(jar).use { archive ->
            for (entry in archive.entries()) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                if (entry.isDirectory) continue
                val name = entry.name
                if (isRuntimeClass(name)) {
                    val previous = classes.putIfAbsent(name, jar)
                    require(previous == null) { "Maven 依赖 ${jar.name} 和 ${previous?.name} 含有重复类 $name" }
                    continue
                }
                require(name.substringAfterLast('.').lowercase() !in setOf("so", "dll", "dylib", "jnilib")) {
                    "Maven JAR ${jar.name} 含有本机库：$name"
                }
                if (name.endsWith(".class") || name.startsWith("META-INF/") &&
                    !(name.startsWith(SERVICES) || name.endsWith(".kotlin_module") || name.endsWith(".version"))) continue
                require(validResourcePath(name)) { "Maven JAR ${jar.name} 占用保留或无效的 APK 路径：$name" }
                val previous = resources[name] ?: sdk.runtimeEntries[name]
                require(previous == null || name.startsWith(SERVICES)) { "Maven JAR ${jar.name} 包含重复资源 $name" }
                require(entry.size in 0..bytesRemaining) { "Maven JAR 运行时资源超过 64 MiB" }
                val output = Files.createTempFile(directory.toPath(), "entry-", ".data").toFile()
                output.outputStream().buffered().use { target ->
                    if (previous != null) {
                        previous.inputStream().use { it.copyTo(target) }
                        target.write('\n'.code)
                    }
                    archive.getInputStream(entry).use { bytesRemaining -= it.copyResource(target, bytesRemaining) }
                }
                resources.put(name, output)?.let { old -> check(old.delete()) { "无法移除已合并的 JVM 资源" } }
            }
        }
    }
    for (jar in sdk.classpath + sdk.androidJar) {
        ZipFile(jar).use { archive ->
            for (entry in archive.entries()) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val dependency = classes[entry.name] ?: continue
                error("Maven JAR ${dependency.name} 与内置 Android SDK 重复提供类 ${entry.name}")
            }
        }
    }
    return resources
}

private fun isRuntimeClass(name: String): Boolean =
    name.endsWith(".class") && !name.startsWith("META-INF/") && name != "module-info.class"

private fun validResourcePath(path: String): Boolean =
    path != "AndroidManifest.xml" && path != "resources.arsc" && !dexEntry.matches(path) &&
        path.substringBefore('/') !in setOf("assets", "res", "lib") &&
        path.split('/').all { segment -> segment.isNotEmpty() && segment != "." && segment != ".." &&
            segment.none { it == '\\' || it == ':' || it.isISOControl() } }

private fun InputStream.copyResource(output: OutputStream, limit: Long): Long {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val count = read(buffer)
        if (count < 0) return total
        total += count
        require(total <= limit) { "Maven JAR 运行时资源超过 64 MiB" }
        output.write(buffer, 0, count)
    }
}
