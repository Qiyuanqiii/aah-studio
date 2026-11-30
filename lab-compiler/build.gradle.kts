import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.attributes.java.TargetJvmEnvironment
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

plugins {
    id("com.android.library")
}

val compilerBuildTools = "36.0.0"
val compilerSdk = 36
android {
    namespace = "dev.aah.lab.compiler"
    compileSdk = compilerSdk
    buildToolsVersion = compilerBuildTools
    defaultConfig { minSdk = 30 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val junitVersion = "4.13.2"
val testCompilerClasspath by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val composeSdkClasspath by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.ANDROID))
        attribute(KotlinPlatformType.attribute, KotlinPlatformType.androidJvm)
    }
}

dependencies {
    implementation(project(":kotlin-host"))
    // This batch compiler runs on ART with annotation processing disabled.
    implementation("org.eclipse.jdt.core.compiler:ecj:4.6.1")
    implementation("com.android.tools:r8:8.13.17")
    implementation("junit:junit:$junitVersion")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.3.21")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testCompilerClasspath("junit:junit:$junitVersion")
    testCompilerClasspath("org.hamcrest:hamcrest-core:1.3")
    composeSdkClasspath(platform("androidx.compose:compose-bom:2026.03.00"))
    composeSdkClasspath("androidx.activity:activity-compose:1.13.0")
    composeSdkClasspath("androidx.compose.foundation:foundation")
    composeSdkClasspath("androidx.compose.ui:ui")
    composeSdkClasspath("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    composeSdkClasspath("androidx.savedstate:savedstate:1.3.3")
    composeSdkClasspath("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    composeSdkClasspath("org.jetbrains.kotlin:kotlin-stdlib:2.3.21")
}

abstract class PrepareComposeSdkAssets : Exec() {
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty
}

val composeSdkScript = layout.projectDirectory.file("tools/prepare_compose_sdk.py")
val composeSdkAbi = providers.gradleProperty("labAbi").orElse("arm64-v8a")
val composeSdkPlatform = androidComponents.sdkComponents.sdkDirectory.map { sdk ->
    sdk.file("platforms/android-$compilerSdk/android.jar").asFile
}
// The AGP builder ships a D8 version matching the Kotlin metadata emitted by 2.3.
val composeSdkDexer = rootProject.buildscript.configurations.getByName("classpath").incoming.artifactView {
    componentFilter { it is ModuleComponentIdentifier && it.group == "com.android.tools.build" && it.module == "builder" }
}.files
val composeSdkCoordinates = providers.provider {
    composeSdkClasspath.incoming.artifacts.artifacts.map { artifact ->
        val component = artifact.id.componentIdentifier as ModuleComponentIdentifier
        "${component.group}:${component.module}:${component.version}"
    }.distinct().sorted()
}
val prepareComposeSdkAssets = tasks.register<PrepareComposeSdkAssets>("prepareComposeSdkAssets") {
    inputs.file(composeSdkScript)
    inputs.file(composeSdkPlatform)
    inputs.files(composeSdkClasspath).withPropertyName("runtimeArtifacts")
    inputs.files(composeSdkDexer).withPropertyName("d8")
    inputs.property("runtimeCoordinates", composeSdkCoordinates)
    inputs.property("abi", composeSdkAbi)
    outputDirectory.set(layout.buildDirectory.dir("compose-sdk/${composeSdkAbi.get()}"))
    doFirst {
        commandLine(listOf(
            "python", composeSdkScript.asFile.absolutePath,
            "--abi", composeSdkAbi.get(),
            "--output", outputDirectory.get().asFile.absolutePath,
            "--android-jar", composeSdkPlatform.get().absolutePath,
            "--java", File(System.getProperty("java.home"), "bin/java").absolutePath,
            "--d8", composeSdkDexer.singleFile.absolutePath,
            "--artifacts",
        ) + composeSdkClasspath.files.map { it.absolutePath } + "--coordinates" + composeSdkCoordinates.get())
    }
}

abstract class PrepareCompilerAssets : DefaultTask() {
    @get:Classpath
    abstract val androidClasspath: ConfigurableFileCollection

    @get:Classpath
    abstract val testClasspath: ConfigurableFileCollection

    @get:InputFile
    abstract val lambdaStubs: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun prepare() {
        val output = outputDirectory.dir("lab-compiler").get().asFile.apply { mkdirs() }
        val androidJar = androidClasspath.files.single { it.name == "android.jar" }

        // ECJ needs class files for symbol resolution. ART's boot classes are DEX.
        // Use the Java standard library stubs from Android, which supplies the runtime APIs.
        ZipFile(androidJar).use { platform ->
            ZipOutputStream(output.resolve("java-api.jar").outputStream().buffered()).use { jar ->
                val javaClasses = platform.entries().asSequence().filter {
                    (it.name.startsWith("java/") || it.name.startsWith("javax/")) && it.name.endsWith(".class")
                }
                for (entry in javaClasses) jar.copyClass(platform, entry)

                // The SDK keeps the compiler-only lambda bootstrap stubs outside android.jar.
                ZipFile(lambdaStubs.get().asFile).use { lambdas ->
                    val missing = lambdas.entries().asSequence().filter { platform.getEntry(it.name) == null }
                    for (entry in missing) jar.copyClass(lambdas, entry)
                }
            }
        }
        testClasspath.files.single { it.name.startsWith("junit-") }.copyTo(output.resolve("junit-api.jar"), overwrite = true)
        testClasspath.files.single { it.name.startsWith("hamcrest-") }.copyTo(output.resolve("hamcrest-api.jar"), overwrite = true)
    }

    private fun ZipOutputStream.copyClass(source: ZipFile, entry: ZipEntry) {
        putNextEntry(ZipEntry(entry.name).apply { time = 0 })
        source.getInputStream(entry).use { it.copyTo(this) }
        closeEntry()
    }
}

androidComponents.onVariants { variant ->
    val suffix = variant.name.replaceFirstChar { it.uppercaseChar() }
    val compilerAssets = tasks.register<PrepareCompilerAssets>("prepare${suffix}CompilerAssets") {
        androidClasspath.from(androidComponents.sdkComponents.bootClasspath)
        testClasspath.from(testCompilerClasspath)
        lambdaStubs.set(androidComponents.sdkComponents.sdkDirectory.map {
            it.file("build-tools/$compilerBuildTools/core-lambda-stubs.jar")
        })
    }
    variant.sources.assets?.addGeneratedSourceDirectory(compilerAssets, PrepareCompilerAssets::outputDirectory)
    variant.sources.assets?.addGeneratedSourceDirectory(prepareComposeSdkAssets, PrepareComposeSdkAssets::outputDirectory)
}
