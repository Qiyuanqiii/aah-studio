plugins {
    id("com.android.library")
}

val manifestToolClasspath by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

android {
    namespace = "dev.aah.apkpack"
    compileSdk = 36
    defaultConfig { minSdk = 30 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation(project(":kotlin-host"))
    implementation("com.android.tools.build:apksig:9.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // The official merger needs OpenJDK's XML parser. These JARs are tool assets, not ART dependencies.
    manifestToolClasspath("com.android.tools.build:manifest-merger:32.1.1")
    manifestToolClasspath("com.android.tools:common:32.1.1")
    manifestToolClasspath("com.android.tools:sdk-common:32.1.1")
    manifestToolClasspath("com.android.tools:sdklib:32.1.1")
    manifestToolClasspath("com.google.guava:guava:33.4.8-jre")
    manifestToolClasspath("com.google.guava:failureaccess:1.0.3")
    manifestToolClasspath("com.google.code.gson:gson:2.11.0")
}

val targetAbi = providers.gradleProperty("labAbi").orElse("arm64-v8a").get()
require(targetAbi in setOf("arm64-v8a", "x86_64"))
val scripts = rootProject.layout.projectDirectory.dir("tools/apk-pack")
val generated = layout.buildDirectory.dir("toolchain/$targetAbi")

abstract class BundleAapt2 : Exec() {
    @get:OutputDirectory abstract val assets: DirectoryProperty
    @get:OutputDirectory abstract val binaries: DirectoryProperty
}

val bundleAapt2 = tasks.register<BundleAapt2>("bundleAapt2") {
    inputs.files(scripts.file("prepare_aapt2.py"), scripts.file("termux-packages.json"),
        rootProject.file("tools/kotlin-runtime/prepare_jre.py"), rootProject.file("tools/termux_download.py"))
    inputs.property("abi", targetAbi)
    assets.set(generated.map { it.dir("assets") })
    binaries.set(generated.map { it.dir("jniLibs") })
    val cache = providers.gradleProperty("aapt2PackageCache").orElse(
        File(System.getProperty("user.home"), ".cache/aah-aapt2").absolutePath,
    )
    commandLine("python", scripts.file("prepare_aapt2.py").asFile.absolutePath,
        "--abi", targetAbi, "--cache-dir", cache.get(), "--output", generated.get().asFile.absolutePath)
}

val compileManifestTool = tasks.register<JavaCompile>("compileManifestTool") {
    source("src/manifest-tool/java")
    classpath = manifestToolClasspath
    destinationDirectory.set(layout.buildDirectory.dir("manifest-tool/classes"))
    options.release.set(17)
}
val manifestToolJar = tasks.register<Jar>("manifestToolJar") {
    archiveFileName.set("aah-manifest-merger.jar")
    destinationDirectory.set(layout.buildDirectory.dir("manifest-tool/jar"))
    from(compileManifestTool.flatMap { it.destinationDirectory })
}

abstract class BundleManifestTool : DefaultTask() {
    @get:Classpath abstract val jars: ConfigurableFileCollection
    @get:OutputDirectory abstract val assets: DirectoryProperty

    @TaskAction fun prepare() {
        val target = assets.dir("apk-pack/manifest-tool").get().asFile
        if (target.exists()) check(target.deleteRecursively())
        check(target.mkdirs())
        for (jar in jars.files) jar.copyTo(target.resolve(jar.name))
    }
}

val bundleManifestTool = tasks.register<BundleManifestTool>("bundleManifestTool") {
    jars.from(manifestToolClasspath, manifestToolJar.flatMap { it.archiveFile })
    assets.set(layout.buildDirectory.dir("manifest-tool/assets"))
}

androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(bundleAapt2, BundleAapt2::assets)
    variant.sources.assets?.addGeneratedSourceDirectory(bundleManifestTool, BundleManifestTool::assets)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(bundleAapt2, BundleAapt2::binaries)
}
