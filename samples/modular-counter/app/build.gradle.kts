plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "dev.aah.sample.modularcounter"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.aah.sample.modularcounter"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
    buildFeatures { compose = true }
}
dependencies {
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2026.03.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.foundation:foundation")
    testImplementation("junit:junit:4.13.2")
}

tasks.register<Copy>("prepareCounterAssets") {
    from("src/main/templates")
    into("src/main/assets")
}
tasks.named("preBuild") { dependsOn("prepareCounterAssets") }
