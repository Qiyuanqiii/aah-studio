plugins { id("com.android.application") }

val workerAbi = providers.gradleProperty("labAbi").orElse("arm64-v8a")
val workerToolchain = providers.gradleProperty("gradleWorkerToolchain").orNull?.let(::file)

android {
    namespace = "dev.aah.gradleworker"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.aah.gradleworker"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += workerAbi.get() }
    }
    if (workerToolchain != null) {
        sourceSets.named("main") {
            assets.directories.add(workerToolchain.resolve("assets").absolutePath)
            jniLibs.directories.add(workerToolchain.resolve("jniLibs").absolutePath)
        }
    }
    androidResources.noCompress += "zip"
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/*.so"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.core:core:1.18.0")
    constraints {
        implementation("androidx.lifecycle:lifecycle-runtime:2.10.0")
        implementation("androidx.collection:collection-jvm:1.5.0")
    }
}

// Host unit tests do not package the companion's on-device toolchain.
val verifyWorkerToolchain = tasks.register("verifyWorkerToolchain") {
    doLast {
        val layout = checkNotNull(workerToolchain) { "Set -PgradleWorkerToolchain to the prepared worker toolchain directory" }
        val native = layout.resolve("jniLibs/${workerAbi.get()}")
        for (asset in listOf("toolchain.zip", "toolchain.sha256")) {
            check(layout.resolve("assets/gradle-worker/$asset").isFile) { "Missing Gradle worker asset $asset in $layout" }
        }
        for (name in listOf("java", "javac", "jlink", "jmod", "jspawnhelper", "aapt2", "sqlitejdbc")) {
            check(native.resolve("libgradle_$name.so").isFile) { "Missing Gradle worker native binary libgradle_$name.so in $native" }
        }
    }
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(verifyWorkerToolchain)
}
