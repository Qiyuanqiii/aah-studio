plugins {
    id("com.android.library")
}

val targetAbi = providers.gradleProperty("labAbi").orElse("arm64-v8a").get()
require(targetAbi in setOf("arm64-v8a", "x86_64"))
val bundled = layout.buildDirectory.dir("bundle/$targetAbi")
val compilerJars by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
}

dependencies {
    compilerJars("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.3.21")
    compilerJars("org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:2.3.21") { isTransitive = false }
    compilerJars("org.jetbrains.kotlin:kotlin-stdlib:2.3.21")
    compilerJars("org.jetbrains:annotations:13.0")
}

val scripts = rootProject.layout.projectDirectory.dir("tools/kotlin-runtime")
val launcher = layout.projectDirectory.file("src/main/c/kotlinc_launcher.c")
val ndk = providers.gradleProperty("kotlinNdkDir").orElse(providers.environmentVariable("ANDROID_NDK_HOME"))
    .orElse(androidComponents.sdkComponents.sdkDirectory.map { it.dir("ndk/27.3.13750724").asFile.absolutePath })
abstract class BundleKotlinHost : Exec() {
    @get:OutputDirectory abstract val assetDirectory: DirectoryProperty
    @get:OutputDirectory abstract val nativeDirectory: DirectoryProperty
}

val bundleKotlinHost = tasks.register<BundleKotlinHost>("bundleKotlinHost") {
    inputs.files(scripts.file("package_toolchain.py"), scripts.file("prepare_jre.py"), launcher,
        rootProject.file("tools/termux_download.py"), scripts.file("ca-certificates-java_1_2026.11.05-1_all.deb"))
    inputs.file(ndk.map { File(it, "source.properties") })
    inputs.property("abi", targetAbi)
    inputs.files(compilerJars).withPropertyName("compilerJars").withNormalizer(ClasspathNormalizer::class)
    assetDirectory.set(bundled.map { it.dir("assets") })
    nativeDirectory.set(bundled.map { it.dir("jniLibs") })
    doFirst {
        val cache = providers.gradleProperty("kotlinJreCache").orNull
            ?: File(System.getProperty("user.home"), ".cache/aah-kotlin-runtime").absolutePath
        commandLine(listOf("python", scripts.file("package_toolchain.py").asFile.absolutePath,
            "--abi", targetAbi, "--cache-dir", cache, "--output", bundled.get().asFile.absolutePath,
            "--ndk", ndk.get(), "--launcher", launcher.asFile.absolutePath,
            "--jars") + compilerJars.files.map { it.absolutePath }.sorted())
    }
}

android {
    namespace = "dev.aah.kotlinhost"
    compileSdk = 36
    defaultConfig { minSdk = 30 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(bundleKotlinHost, BundleKotlinHost::assetDirectory)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(bundleKotlinHost, BundleKotlinHost::nativeDirectory)
}
