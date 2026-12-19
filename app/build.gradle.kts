plugins {
    id("com.android.application")
}
val labAbi = providers.gradleProperty("labAbi").orElse("arm64-v8a")
android {
    namespace = "dev.aah"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.aah"
        minSdk = 30
        targetSdk = 36
        versionCode = 21
        versionName = "0.1.1 Beta"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += labAbi.get() }
    }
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
    implementation(project(":engine-lab"))
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
