package dev.aah.lab

internal class ComposeProjectTemplate(applicationId: String, appName: String) {
    init {
        require(applicationId.length <= 255 && packageId.matches(applicationId) &&
            applicationId.split('.').none { it in reservedWords }) {
            "applicationId 须为有效的包名，例如 com.example.myapp"
        }
        require(appName.isNotBlank() && appName.length <= 80 && appName.none { it.isISOControl() || it in '\ufffe'..'\uffff' } &&
            Charsets.UTF_8.newEncoder().canEncode(appName)) { "应用名称须为 1 至 80 个字符的单行文本" }
    }

    val activityPath = "app/src/main/kotlin/${applicationId.replace('.', '/')}/MainActivity.kt"

    val files = linkedMapOf(
        "settings.gradle.kts" to source("""
            pluginManagement {
                repositories { google(); mavenCentral(); gradlePluginPortal() }
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories { google(); mavenCentral() }
            }
            rootProject.name = "${applicationId.substringAfterLast('.')}"
            include(":app")
        """),
        "build.gradle.kts" to source("""
            plugins {
                id("com.android.application") version "9.1.1" apply false
                id("org.jetbrains.kotlin.plugin.compose") version "2.3.21" apply false
            }
        """),
        "gradle.properties" to "android.useAndroidX=true\n",
        "app/build.gradle.kts" to source("""
            plugins {
                id("com.android.application")
                id("org.jetbrains.kotlin.plugin.compose")
            }
            android {
                namespace = "$applicationId"
                compileSdk = 36
                defaultConfig {
                    applicationId = "$applicationId"
                    minSdk = 30
                    targetSdk = 36
                    versionCode = 1
                    versionName = "1.0"
                }
                buildFeatures { compose = true }
            }
            dependencies {
                implementation(platform("androidx.compose:compose-bom:2026.03.00"))
                implementation("androidx.activity:activity-compose:1.13.0")
                implementation("androidx.compose.foundation:foundation")
                testImplementation("junit:junit:4.13.2")
            }
        """),
        "app/src/main/AndroidManifest.xml" to source("""
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application android:label="@string/app_name" android:theme="@android:style/Theme.Material.Light.NoActionBar">
                    <activity android:name=".MainActivity" android:exported="true">
                        <intent-filter>
                            <action android:name="android.intent.action.MAIN" />
                            <category android:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                </application>
            </manifest>
        """),
        "app/src/main/res/values/strings.xml" to source("""
            <resources>
                <string name="app_name" formatted="false">"${stringResource(appName)}"</string>
            </resources>
        """),
        activityPath to source("""
            package $applicationId

            import android.os.Bundle
            import androidx.activity.ComponentActivity
            import androidx.activity.compose.setContent
            import androidx.compose.foundation.layout.Box
            import androidx.compose.foundation.layout.fillMaxSize
            import androidx.compose.foundation.text.BasicText
            import androidx.compose.ui.Alignment
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.res.stringResource

            class MainActivity : ComponentActivity() {
                override fun onCreate(savedInstanceState: Bundle?) {
                    super.onCreate(savedInstanceState)
                    setContent {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            BasicText(stringResource(R.string.app_name))
                        }
                    }
                }
            }
        """),
    )

    val summary: String
        get() = buildString {
            appendLine("已创建 Compose 工程。可编辑的文件：")
            files.keys.forEach { appendLine(it) }
            append("内置 API 包括 Compose Foundation（Canvas、BasicText、布局、点击和手势）、UI 和 Runtime（remember、mutableStateOf、LaunchedEffect）。")
        }

    private companion object {
        val packageId = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
        // The namespace must compile in Kotlin and in the generated Java R class.
        val reservedWords = setOf(
            "abstract", "as", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
            "continue", "default", "do", "double", "else", "enum", "extends", "false", "final", "finally", "float",
            "for", "fun", "goto", "if", "implements", "import", "in", "instanceof", "int", "interface", "is", "long",
            "native", "new", "null", "object", "package", "private", "protected", "public", "return", "short", "static",
            "strictfp", "super", "switch", "synchronized", "this", "throw", "throws", "transient", "true", "try",
            "typealias", "typeof", "val", "var", "void", "volatile", "when", "while",
        )

        fun source(text: String) = text.trimIndent() + "\n"

        fun stringResource(text: String): String = buildString {
            for (char in text) append(when (char) {
                '<' -> "&lt;"
                '>' -> "&gt;"
                '&' -> "&amp;"
                '"' -> "\\&quot;"
                '\'' -> "\\'"
                '\\' -> "\\\\"
                else -> char
            })
        }
    }
}
