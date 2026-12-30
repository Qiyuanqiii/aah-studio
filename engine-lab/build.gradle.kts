plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}
val labAbi = providers.gradleProperty("labAbi").orElse("arm64-v8a").get()
require(labAbi in setOf("arm64-v8a", "x86_64")) { "Unsupported labAbi: $labAbi" }

android {
    namespace = "dev.aah.lab"
    compileSdk = 36
    defaultConfig {
        minSdk = 30
        ndk { abiFilters += labAbi }
    }
    buildTypes {
        getByName("debug") {
            // Explicitly opt in only for a personal, locally run integration test.
            val localPlan = providers.gradleProperty("aahLocalChatGpt").orNull == "true"
            buildConfigField("boolean", "LOCAL_CHATGPT", localPlan.toString())
        }
        getByName("release") { buildConfigField("boolean", "LOCAL_CHATGPT", "false") }
    }
    buildFeatures {
        buildConfig = true
        aidl = true
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
tasks.named("preBuild").configure {
    doFirst {
        for (name in listOf("libcodex.so", "libssl3.so", "libcrypto3.so")) {
            check(project.file("src/main/jniLibs/$labAbi/$name").isFile) {
                "Missing $name. Run python engine-lab/tools/prepare_codex.py --abi $labAbi"
            }
        }
    }
}

abstract class BundleStudioFont : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val font: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val license: RegularFileProperty

    @get:OutputDirectory
    abstract val resources: DirectoryProperty

    @TaskAction
    fun bundle() {
        val directory = resources.get().asFile
        font.get().asFile.copyTo(directory.resolve("font/studio_oppo_sans.ttf"), overwrite = true)
        license.get().asFile.copyTo(directory.resolve("raw/studio_oppo_sans_license.txt"), overwrite = true)
    }
}

val studioFontSource = rootProject.layout.projectDirectory.dir("docs/ui-demo/fonts")
val bundleStudioFont = tasks.register<BundleStudioFont>("bundleStudioFont") {
    font.set(studioFontSource.file("OPPO Sans 4.0.ttf"))
    license.set(studioFontSource.file("OPPO Sans 4.0 License Notice.txt"))
    resources.set(layout.buildDirectory.dir("generated/studio-font/res"))
}

androidComponents.onVariants { variant ->
    variant.sources.res?.addGeneratedSourceDirectory(bundleStudioFont, BundleStudioFont::resources)
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    // Local provider tests need Android's org.json behavior, not mockable android.jar stubs.
    testImplementation("com.vaadin.external.google:android-json:0.0.20131108.vaadin1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    implementation(project(":lab-compiler"))
    implementation(project(":apk-pack"))
    implementation("androidx.core:core:1.18.0")
    implementation("androidx.javascriptengine:javascriptengine:1.1.1")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.eclipse.jgit:org.eclipse.jgit:7.8.1.202611041320-r")
    implementation("com.google.re2j:re2j:1.8")
    // Only ReleaseSigningStore uses this provider instance; never installed into Android's provider order.
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("io.github.optimumcode:json-schema-validator-jvm:0.5.4")
    implementation("org.yaml:snakeyaml:2.4")
    implementation(platform("androidx.compose:compose-bom:2026.03.00"))
    api("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
}
