package dev.aah.apkpack

import android.content.Context
import android.util.Xml
import dev.aah.lab.compiler.KotlinToolchain
import kotlinx.coroutines.Dispatchers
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
    ): ApkResources = withContext(Dispatchers.IO) {
        require(packageName.matches(namespace) && packageName.matches(applicationId)) { "无效的 Android 包名" }
        require(minSdk in 30..targetSdk && versionCode > 0 && versionName.isNotBlank()) { "无效的 Android SDK 或版本配置" }
        require(androidJar.isFile) { "缺少 Android SDK 的 android.jar" }
        val source = File(appDirectory, "src/main")
        val manifest = File(source, "AndroidManifest.xml")
        require(manifest.isFile) { "缺少 app/src/main/AndroidManifest.xml" }
        val working = File(workDirectory.absoluteFile, "apk-resources")
        check(working.mkdirs()) { "无法创建资源构建目录 $working" }
        val libraries = dependencyAars.mapIndexed { index, aar ->
            unpackLibrary(aar, File(working, "library-$index"))
        }
        val mergedManifest = File(working, "AndroidManifest.xml")
        val mergerClasspath = extractMerger(working)
        val mergeArguments = listOf(manifest.absolutePath, mergedManifest.path, namespace, applicationId,
            minSdk.toString(), targetSdk.toString(), versionCode.toString(), versionName) + libraries.map { it.manifest.path }
        var manifestDiagnostics = ""
        val merged = runInterruptible {
            KotlinToolchain(app).mergeManifest(mergerClasspath, mergeArguments) { manifestDiagnostics = it }
        }
        check(merged && mergedManifest.isFile) { "AndroidManifest.xml 合并失败\n$manifestDiagnostics" }

        // Resource and asset collisions resolve in project, direct dependency, then transitive dependency order.
        val assetDirectories = libraries.asReversed().map { File(it.directory, "assets") } + File(source, "assets")
        val mergedAssets = File(working, "assets")
        for (assets in assetDirectories.filter(File::isDirectory)) {
            check(assets.copyRecursively(mergedAssets, overwrite = true)) { "无法合并 ${assets.absolutePath}" }
        }
        val resourceDirectories = libraries.asReversed().map { File(it.directory, "res") to it.archive.name } +
            (File(source, "res") to "项目")
        val overlays = buildList {
            resourceDirectories.forEachIndexed { index, (resources, label) ->
                if (resources.isDirectory && resources.walkTopDown().any(File::isFile)) {
                    val compiled = File(working, "res-$index.zip")
                    aapt2.run(working, "编译 $label 资源", listOf("compile", "--dir", resources.absolutePath, "-o", compiled.path))
                    addAll(listOf("-R", compiled.path))
                }
            }
        }
        val generated = File(working, "java").apply { check(mkdirs()) }
        val symbols = File(working, "R.txt")
        val apk = File(working, "resources.apk")
        val link = listOf("link", "--manifest", mergedManifest.path, "-I", androidJar.absolutePath,
            "-o", apk.path, "--auto-add-overlay", "--custom-package", namespace, "--non-final-ids",
            "--java", generated.path, "--output-text-symbols", symbols.path)
        val assets = if (mergedAssets.isDirectory) listOf("-A", mergedAssets.path) else emptyList()
        aapt2.run(working, "链接 Android 资源", link + assets + overlays)
        val appR = File(generated, namespace.replace('.', '/') + "/R.java")
        val sourceFiles = listOf(appR).filter(File::isFile) + writeLibraryResourceSources(libraries, symbols, generated, namespace)
        ApkResources(apk, sourceFiles, applicationId, minSdk, targetSdk, versionCode)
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

    private fun unpackLibrary(archive: File, directory: File): ResourceLibrary {
        check(directory.mkdirs())
        ZipFile(archive).use { zip ->
            for (entry in zip.entries().asSequence().filterNot { it.isDirectory }) {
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
        val manifest = File(directory, "AndroidManifest.xml")
        val libraryNamespace = manifest.inputStream().use { input ->
            val parser = Xml.newPullParser()
            parser.setInput(input, null)
            parser.nextTag()
            check(parser.name == "manifest") { "无效的 AAR 清单 ${archive.name}" }
            parser.getAttributeValue(null, "package").orEmpty()
        }
        check(packageName.matches(libraryNamespace)) { "AAR 缺少资源命名空间 ${archive.name}" }
        return ResourceLibrary(archive, directory, manifest, libraryNamespace)
    }

    private fun extractMerger(working: File): List<File> {
        val assetDirectory = "apk-pack/manifest-tool"
        val destination = File(working, "manifest-tool").apply { check(mkdirs()) }
        val jars = app.assets.list(assetDirectory).orEmpty().filter { it.endsWith(".jar") }.sorted()
        check("aah-manifest-merger.jar" in jars) { "APK 中缺少 Android 清单合并工具" }
        return jars.map { jar ->
            File(destination, jar).apply {
                app.assets.open("$assetDirectory/$jar").use { input -> outputStream().use { input.copyTo(it) } }
                check(setReadOnly()) { "无法保护清单工具 $jar" }
            }
        }
    }

    private companion object { val packageName = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+") }
}

internal fun validArchivePath(name: String): Boolean =
    '\\' !in name && ':' !in name && '\u0000' !in name && name.split('/').none { it.isEmpty() || it == "." || it == ".." }
