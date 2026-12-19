package dev.aah.apkpack

import android.content.Context
import android.os.Build
import android.util.Xml
import dev.aah.lab.compiler.KotlinToolchain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipFile

class ApkResources internal constructor(
    val resourcesApk: File,
    val generatedSources: List<File>,
    internal val applicationId: String,
    internal val minSdk: Int,
    internal val targetSdk: Int,
    internal val versionCode: Int,
)

class DeviceApkBuilder(context: Context) {
    private val app = context.applicationContext
    private val aapt2 = Aapt2(app)

    /** Compile the actual project's resources, merge the bundled AARs and emit a matching R source set. */
    suspend fun prepare(
        appDirectory: File,
        workDirectory: File,
        androidJar: File,
        dependencyAars: List<File>,
        namespace: String,
        applicationId: String,
        minSdk: Int,
        targetSdk: Int,
        versionCode: Int,
        versionName: String,
        cacheObserver: (String, Boolean) -> Unit = { _, _ -> },
    ): ApkResources = withContext(Dispatchers.IO) {
        require(packageName.matches(namespace) && packageName.matches(applicationId)) { "无效的 Android 包名" }
        require(minSdk in 30..targetSdk && versionCode > 0 && versionName.isNotBlank()) { "无效的 Android SDK 或版本配置" }
        require(androidJar.isFile) { "缺少 Android SDK 的 android.jar" }
        val source = File(appDirectory, "src/main")
        val manifest = File(source, "AndroidManifest.xml")
        require(manifest.isFile) { "缺少 app/src/main/AndroidManifest.xml" }
        val working = File(workDirectory.absoluteFile, "apk-resources")
        check(working.mkdirs()) { "无法创建资源构建目录 $working" }
        val tools = runInterruptible { bundledTools() }
        val cache = DependencyResourceCache(File(app.codeCacheDir, "apk-pack-resources"))
        cache.use(working, key = {
            val sdk = File(app.codeCacheDir.canonicalFile, "compose-sdk/${tools.sdkRevision}")
            if (isBundledResourceSet(sdk, androidJar, dependencyAars)) resourceCacheKey(dependencyAars, tools) else null
        }, build = { image ->
            val nativeLibraries = File(image, "aapt2")
            runInterruptible {
                aapt2.installLibraries(nativeLibraries)
                extractMerger(image, tools.mergerJars.keys)
            }
            compileLibraries(image, dependencyAars, ::libraryNamespace, cacheObserver) { archive, resources, output ->
                aapt2.run(working, nativeLibraries, "编译 ${archive.name} 资源",
                    compileResourceArguments(resources.absolutePath, output.path))
            }
        }) { image, hit ->
            val nativeLibraries = File(image, "aapt2")
            val libraries = resourceLibraries(image, dependencyAars)
            val overlays = libraryOverlays(libraries, hit, cacheObserver).toMutableList()
            val mergedManifest = File(working, "AndroidManifest.xml")
            val mergerClasspath = tools.mergerJars.keys.map { File(image, "manifest-tool/$it") }
            val mergeArguments = listOf(manifest.absolutePath, mergedManifest.path, namespace, applicationId,
                minSdk.toString(), targetSdk.toString(), versionCode.toString(), versionName) + libraries.map { it.manifest.path }
            var manifestDiagnostics = ""
            val merged = runInterruptible {
                KotlinToolchain(app).mergeManifest(mergerClasspath, mergeArguments) { manifestDiagnostics = it }
            }
            check(merged && mergedManifest.isFile) { "AndroidManifest.xml 合并失败\n$manifestDiagnostics" }

            val mergedAssets = File(working, "assets")
            runInterruptible { mergeAssets(libraries, source, mergedAssets) }
            val resources = File(source, "res")
            if (resources.isDirectory && resources.walkTopDown().any(File::isFile)) {
                val compiled = File(working, "project-res.zip")
                aapt2.run(working, nativeLibraries, "编译 项目 资源", compileResourceArguments(resources.absolutePath, compiled.path))
                overlays.add(compiled)
            }
            val generated = File(working, "java").apply { check(mkdirs()) }
            val symbols = File(working, "R.txt")
            val apk = File(working, "resources.apk")
            val link = listOf("link", "--manifest", mergedManifest.path, "-I", androidJar.absolutePath,
                "-o", apk.path, "--auto-add-overlay", "--custom-package", namespace, "--non-final-ids",
                "--java", generated.path, "--output-text-symbols", symbols.path)
            val assets = if (mergedAssets.isDirectory) listOf("-A", mergedAssets.path) else emptyList()
            aapt2.run(working, nativeLibraries, "链接 Android 资源", link + assets + overlays.flatMap { listOf("-R", it.path) })
            val appR = File(generated, namespace.replace('.', '/') + "/R.java")
            val sourceFiles = listOf(appR).filter(File::isFile) + writeLibraryResourceSources(libraries, symbols, generated, namespace)
            ApkResources(apk, sourceFiles, applicationId, minSdk, targetSdk, versionCode)
        }
    }

    /** Package the project's compiled DEX, standalone runtime and linked APK, then sign with the imported key or the device key. */
    suspend fun assemble(
        resources: ApkResources,
        projectDex: List<File>,
        dependencyDex: List<File>,
        runtimeEntries: Map<String, File>,
        output: File,
        releaseKey: ReleaseSigningKey? = null,
    ): File = withContext(Dispatchers.IO) {
        ApkSigning(app).assemble(resources, projectDex, dependencyDex, runtimeEntries, output.absoluteFile, releaseKey)
    }

    private fun libraryNamespace(archive: File, manifest: File): String {
        val libraryNamespace = manifest.inputStream().use { input ->
            val parser = Xml.newPullParser()
            parser.setInput(input, null)
            parser.nextTag()
            check(parser.name == "manifest") { "无效的 AAR 清单 ${archive.name}" }
            parser.getAttributeValue(null, "package").orEmpty()
        }
        check(packageName.matches(libraryNamespace)) { "AAR 缺少资源命名空间 ${archive.name}" }
        return libraryNamespace
    }

    private fun bundledTools(): ResourceTools {
        val jars = app.assets.list(MERGER).orEmpty().filter { it.endsWith(".jar") }.sorted()
        check("aah-manifest-merger.jar" in jars) { "APK 中缺少 Android 清单合并工具" }
        fun revision(path: String) = app.assets.open(path).bufferedReader().use { it.readText().trim() }.also {
            check(it.matches(Regex("[a-f0-9]{64}"))) { "无效的内置工具版本标识" }
        }
        check(aapt2.executable.canExecute()) { "APK 中缺少可执行的 AAPT2" }
        return ResourceTools(
            abi = Build.SUPPORTED_ABIS.joinToString(","),
            sdkRevision = revision("compose-sdk/sdk.sha256"),
            runtimeRevision = revision("kotlin-host/runtime.sha256"),
            aapt2 = aapt2.executable.inputStream().use { it.resourceSha256() },
            libraries = aapt2.libraryRevision,
            mergerJars = jars.associateWith { jar -> app.assets.open("$MERGER/$jar").use { it.resourceSha256() } },
            compileArguments = compileResourceArguments("<res>", "<output>"),
        )
    }

    private fun extractMerger(image: File, jars: Set<String>) {
        val destination = File(image, "manifest-tool").apply { check(mkdir()) }
        for (jar in jars) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            File(destination, jar).apply {
                app.assets.open("$MERGER/$jar").use { input -> outputStream().use { input.copyTo(it) } }
                check(setReadOnly()) { "无法保护清单工具 $jar" }
            }
        }
    }

    private companion object {
        const val MERGER = "apk-pack/manifest-tool"
    }
}

private val packageName = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")

internal fun isBundledResourceSet(sdk: File, androidJar: File, archives: List<File>): Boolean {
    val aar = File(sdk, "aar").toPath()
    return androidJar.canonicalFile == File(sdk, "android.jar") && archives.isNotEmpty() &&
        archives.all { it.canonicalFile.toPath().startsWith(aar) && it.extension == "aar" }
}

internal suspend fun compileLibraries(
    image: File,
    archives: List<File>,
    namespace: (File, File) -> String,
    cacheObserver: (String, Boolean) -> Unit,
    compile: suspend (File, File, File) -> Unit,
) {
    for (index in archives.indices.reversed()) {
        val archive = archives[index]
        val directory = File(image, "library-$index")
        runInterruptible {
            unpackLibrary(archive, directory)
            File(directory, "namespace").writeText(namespace(archive, File(directory, "AndroidManifest.xml")))
        }
        val resources = File(directory, "res")
        if (resources.isDirectory && resources.walkTopDown().any(File::isFile)) {
            val compiled = File(directory, "compiled.zip")
            cacheObserver("aar", false)
            compile(archive, resources, compiled)
            currentCoroutineContext().ensureActive()
            check(compiled.isFile && compiled.length() > 0) { "AAPT2 未生成 ${archive.name} 的资源" }
            check(resources.deleteRecursively())
        }
    }
}

internal fun resourceLibraries(image: File, archives: List<File>) = archives.mapIndexed { index, archive ->
    val directory = File(image, "library-$index")
    val namespace = File(directory, "namespace").readText()
    check(packageName.matches(namespace)) { "无效的 AAR 命名空间 ${archive.name}" }
    ResourceLibrary(archive, directory, File(directory, "AndroidManifest.xml"), namespace)
}

// The last overlay wins. Direct dependencies precede transitive ones in the SDK list.
internal fun libraryOverlays(
    libraries: List<ResourceLibrary>,
    hit: Boolean,
    cacheObserver: (String, Boolean) -> Unit,
): List<File> = libraries.asReversed().mapNotNull { library ->
    File(library.directory, "compiled.zip").takeIf(File::isFile)?.also { if (hit) cacheObserver("aar", true) }
}

internal fun mergeAssets(libraries: List<ResourceLibrary>, source: File, mergedAssets: File) {
    val directories = libraries.asReversed().map { File(it.directory, "assets") } + File(source, "assets")
    for (assets in directories.filter(File::isDirectory)) {
        check(assets.copyRecursively(mergedAssets, overwrite = true)) { "无法合并 ${assets.absolutePath}" }
    }
}

private fun unpackLibrary(archive: File, directory: File) {
    check(directory.mkdirs())
    ZipFile(archive).use { zip ->
        for (entry in zip.entries().asSequence().filterNot { it.isDirectory }) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val name = entry.name
            if (name != "AndroidManifest.xml" && name != "R.txt" &&
                !name.startsWith("res/") && !name.startsWith("assets/")) continue
            require(validArchivePath(name)) { "无效的资源路径 ${archive.name}: $name" }
            val target = File(directory, name)
            val parent = checkNotNull(target.parentFile)
            check(parent.isDirectory || parent.mkdirs())
            check(target.createNewFile()) { "重复 AAR 文件 ${archive.name}: $name" }
            zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
        }
    }
}

internal fun validArchivePath(name: String): Boolean =
    '\\' !in name && ':' !in name && '\u0000' !in name && name.split('/').none { it.isEmpty() || it == "." || it == ".." }
