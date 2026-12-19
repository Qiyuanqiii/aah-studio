package dev.aah.lab.compiler

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

class ComposeSdk internal constructor(root: File) {
    internal val revision = root.name
    val androidJar = File(root, "android.jar")
    val dependencyAars = filesUnder(root, "aar", "aar")
    val dependencyDex = dexFiles(File(root, "dex"))
    val runtimeEntries: Map<String, File> = File(root, "runtime").let { directory ->
        directory.walkTopDown().filter { it.isFile }.associateBy { it.relativeTo(directory).invariantSeparatorsPath }
    }
    val providedMavenVersions: Map<String, String> = File(root, "maven-coordinates.txt").readLines().associate { coordinate ->
        coordinate.substringBeforeLast(':') to coordinate.substringAfterLast(':')
    }

    internal val classpath = filesUnder(root, "classpath", "jar")

    init {
        check(androidJar.isFile && classpath.isNotEmpty() && dependencyAars.isNotEmpty() && dependencyDex.isNotEmpty()) {
            "离线 Compose SDK 缺少编译依赖"
        }
    }

    private fun filesUnder(root: File, directory: String, extension: String): List<File> =
        File(root, directory).walkTopDown().filter { it.isFile && it.extension == extension }.sorted().toList()
}

data class JavaLibraryModule(
    val name: String,
    val directory: File,
    val projectDependencies: List<String> = emptyList(),
    val mavenJars: List<File> = emptyList(),
    val runtimeOnlyJars: List<File> = emptyList(),
)

data class ComposeBuildDependencies(
    val javaLibraries: List<JavaLibraryModule> = emptyList(),
    val projectDependencies: List<String> = emptyList(),
    val mavenJars: List<File> = emptyList(),
    val runtimeOnlyJars: List<File> = emptyList(),
)

data class ComposeCompilation(
    val dex: List<File>,
    val tests: DeviceCompiler.Result?,
    val runtimeEntries: Map<String, File> = emptyMap(),
)

class ComposeSdkCompiler(context: Context) {
    private val app = context.applicationContext

    fun prepare(): ComposeSdk = synchronized(installLock) {
        val revision = app.assets.open("compose-sdk/sdk.sha256").bufferedReader().use { it.readText().trim() }
        check(revision.matches(Regex("[a-f0-9]{64}"))) { "无效的 Compose SDK 版本标识" }
        val cache = File(app.codeCacheDir, "compose-sdk").canonicalFile.apply {
            check(isDirectory || mkdirs()) { "无法创建 Compose SDK 缓存" }
        }
        val image = File(cache, revision)
        if (!image.isDirectory) install(cache, image, revision)
        ComposeSdk(image)
    }

    fun compile(
        appDirectory: File,
        workDirectory: File,
        sdk: ComposeSdk,
        generatedSources: List<File>,
        minSdk: Int,
        dependencies: ComposeBuildDependencies = ComposeBuildDependencies(),
    ): ComposeCompilation = compile(appDirectory, workDirectory, sdk, generatedSources, minSdk, dependencies, null) { _, _ -> }

    fun compile(
        appDirectory: File,
        workDirectory: File,
        sdk: ComposeSdk,
        generatedSources: List<File>,
        minSdk: Int,
        dependencies: ComposeBuildDependencies,
        cacheScope: String?,
        cacheObserver: (String, Boolean) -> Unit,
    ): ComposeCompilation = DeviceCompiler(app).compileComposeApp(
        appDirectory, workDirectory, sdk, generatedSources, minSdk, dependencies, cacheScope, cacheObserver,
    )

    private fun install(cache: File, image: File, revision: String) {
        val stage = Files.createTempDirectory(cache.toPath(), "install-").toFile()
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            app.assets.open("compose-sdk/sdk.zip").use { asset ->
                val checked = DigestInputStream(asset.buffered(), digest)
                ZipInputStream(checked).use { zip ->
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        val entry = zip.nextEntry ?: break
                        val file = File(stage, entry.name)
                        check(file.canonicalFile == file && file.toPath().startsWith(stage.toPath()) && !entry.isDirectory) {
                            "Compose SDK 包含无效路径 ${entry.name}"
                        }
                        check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
                        check(file.createNewFile()) { "Compose SDK 包含重复路径 ${entry.name}" }
                        file.outputStream().use { zip.copyTo(it) }
                        zip.closeEntry()
                    }
                    val buffer = ByteArray(8192)
                    while (checked.read(buffer) >= 0) { /* include the ZIP central directory in the digest */ }
                }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == revision) { "Compose SDK 资产校验失败" }
            expandAarClasspath(stage)
            ComposeSdk(stage)
            Files.move(stage.toPath(), image.toPath(), ATOMIC_MOVE)
        } finally {
            if (stage.exists()) stage.deleteRecursively()
        }
    }

    private fun expandAarClasspath(stage: File) {
        val aars = File(stage, "aar").walkTopDown().filter { it.isFile && it.extension == "aar" }
        for (aar in aars) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val destination = File(stage, "classpath/${checkNotNull(aar.parentFile).name}")
            ZipFile(aar).use { archive ->
                for (entry in archive.entries()) {
                    if (entry.name != "classes.jar" && !(entry.name.startsWith("libs/") && entry.name.endsWith(".jar"))) continue
                    check(destination.isDirectory || destination.mkdirs())
                    val jar = File(destination, entry.name.substringAfterLast('/'))
                    check(jar.createNewFile()) { "Compose SDK 包含重复依赖 ${entry.name}" }
                    archive.getInputStream(entry).use { source -> jar.outputStream().use { source.copyTo(it) } }
                }
            }
        }
    }

    private companion object { val installLock = Any() }
}

internal fun dexFiles(directory: File): List<File> = directory.listFiles().orEmpty()
    .filter { it.isFile && it.extension == "dex" }
    .sortedBy { it.nameWithoutExtension.removePrefix("classes").toIntOrNull() ?: 1 }
