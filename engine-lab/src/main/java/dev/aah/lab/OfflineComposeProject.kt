package dev.aah.lab

import dev.aah.lab.compiler.DeviceCompiler
import java.io.File
import java.util.Properties

/** Reads the declarative project configuration supported by the bundled SDK. */
internal data class OfflineComposeProject(
    val namespace: String, val applicationId: String, val minSdk: Int, val targetSdk: Int,
    val versionCode: Int, val versionName: String,
    val appDependencies: ModuleDependencies, val libraries: Map<String, ModuleDependencies>, val preBuild: List<CopyInputs>,
    val repositoryUrl: String?,
) {
    fun requiredLibraries(): Map<String, ModuleDependencies> {
        val ordered = linkedMapOf<String, ModuleDependencies>()
        val visiting = mutableSetOf<String>()
        fun visit(name: String) {
            if (name in ordered) return
            require(visiting.add(name)) { "模块依赖出现循环：:$name" }
            val library = libraries.getValue(name)
            library.projects.forEach(::visit)
            visiting.remove(name)
            ordered[name] = library
        }
        appDependencies.projects.forEach(::visit)
        return ordered
    }

    companion object {
        private const val BOM = "androidx.compose:compose-bom:2026.03.00"
        private const val ACTIVITY = "androidx.activity:activity-compose:1.13.0"
        private val packageId = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+")
        fun read(root: File): OfflineComposeProject {
            fun script(path: String): String {
                val file = root.resolve(path)
                require(file.isFile && file.length() <= 256 * 1024) { "缺少有效的 Gradle Kotlin 配置：$path" }
                return file.readText()
            }
            val settings = readGradleSettings(script("settings.gradle.kts"))
            val modules = settings.modules
            BuildTokens(script("build.gradle.kts"), "build.gradle.kts").apply {
                match("""
                    plugins {
                        id("com.android.application") version "9.1.1" apply false
                        id("org.jetbrains.kotlin.plugin.compose") version "2.3.21" apply false
                    }
                """)
                end()
            }
            val propertiesFile = root.resolve("gradle.properties")
            if (propertiesFile.isFile) {
                val props = Properties().apply { propertiesFile.reader().use { load(it) } }
                require(props.stringPropertyNames().all { it in setOf("android.useAndroidX", "org.gradle.jvmargs", "kotlin.code.style") }
                    && props.getProperty("android.useAndroidX", "true") == "true") { "gradle.properties 含有离线构建器未支持的选项" }
            }
            val values = mutableMapOf<String, String>()
            val plugins = mutableSetOf<String>()
            val dependencies = mutableSetOf<String>()
            val external = ModuleDependencies()
            val tasks = ProjectTasks()
            val input = BuildTokens(script("app/build.gradle.kts"), "app/build.gradle.kts")
            fun next() = input.next()
            fun expect(wanted: String) = input.expect(wanted)
            fun literal() = input.literal()
            val blocks = setOf("plugins", "android", "android.defaultConfig", "android.buildFeatures", "dependencies")
            val strings = setOf("android.namespace", "android.defaultConfig.applicationId", "android.defaultConfig.versionName")
            val numbers = setOf("android.compileSdk", "android.defaultConfig.minSdk", "android.defaultConfig.targetSdk", "android.defaultConfig.versionCode")
            fun block(prefix: String) {
                while (input.more) {
                    val name = next()
                    if (name == "}") {
                        require(prefix.isNotEmpty()) { "构建脚本多出右括号" }
                        return
                    }
                    val key = if (prefix.isEmpty()) name else "$prefix.$name"
                    when {
                        key in blocks -> { expect("{"); block(key) }
                        key == "plugins.id" -> { expect("("); plugins += literal(); expect(")") }
                        key in strings || key in numbers || key == "android.buildFeatures.compose" -> {
                            expect("=")
                            require(values.put(key, if (key in strings) literal() else next()) == null) { "重复声明 $key" }
                        }
                        key == "dependencies.implementation" || key == "dependencies.testImplementation" -> {
                            if (name == "testImplementation") {
                                val test = input.argument()
                                require(test == "junit:junit:4.13.2") { "仅支持内置测试库，读到 $test" }
                                dependencies += test
                            } else {
                                // Platform and versionless Compose dependencies are supplied by the embedded SDK.
                                expect("(")
                                when {
                                    input.take("platform") -> {
                                        val bom = input.argument()
                                        require(bom == BOM) { "不支持 Compose BOM $bom" }
                                        dependencies += "platform:$bom"
                                    }
                                    input.take("project") -> {
                                        val target = input.argument()
                                        require(target.startsWith(":") && target.drop(1) in modules - "app") { "未知库模块 $target" }
                                        external.projects += target.drop(1)
                                    }
                                    else -> {
                                        val dep = literal()
                                        if (dep in setOf(ACTIVITY, "androidx.compose.foundation:foundation",
                                                "androidx.compose.ui:ui", "androidx.compose.runtime:runtime")) dependencies += dep
                                        else external.addCoordinate(dep)
                                    }
                                }
                                expect(")")
                            }
                        }
                        key == "tasks" -> tasks.read(input)
                        else -> input.reject("不支持 Gradle 配置 $key", atPreviousToken = true)
                    }
                }
                require(prefix.isEmpty()) { "构建脚本缺少右括号：$prefix" }
            }
            block("")
            require(plugins == setOf("com.android.application", "org.jetbrains.kotlin.plugin.compose")
                && values["android.buildFeatures.compose"] == "true") { "需要启用 Android application 和 Compose 插件" }
            require("platform:$BOM" in dependencies && ACTIVITY in dependencies && "androidx.compose.foundation:foundation" in dependencies) {
                "请选择使用内置 Compose BOM、activity-compose 和 foundation 的工程"
            }
            require("junit:junit:4.13.2" in dependencies || !DeviceCompiler.hasComposeTestSources(root.resolve("app"))) {
                "测试需要声明 junit:junit:4.13.2"
            }
            fun value(key: String) = requireNotNull(values[key]) { "缺少 Gradle 配置 $key" }
            val namespace = value("android.namespace")
            val appId = value("android.defaultConfig.applicationId")
            val min = value("android.defaultConfig.minSdk").toInt()
            val target = value("android.defaultConfig.targetSdk").toInt()
            val version = value("android.defaultConfig.versionCode").toInt()
            require(packageId.matches(namespace) && packageId.matches(appId)) { "namespace 或 applicationId 无效" }
            require(value("android.compileSdk") == "36" && min in 30..36 && target in min..36 && version > 0) { "内置平台为 SDK 36，最低支持 API 30；versionCode 须为正数" }
            val libraries = (modules - "app").associateWith { module ->
                val path = "$module/build.gradle.kts"
                val library = BuildTokens(script(path), path)
                library.match("""plugins { id("java-library") }""")
                ModuleDependencies().apply {
                    while (library.more) {
                        library.match("dependencies {")
                        while (!library.take("}")) {
                            library.expect("implementation")
                            read(library)
                        }
                    }
                    require(projects.all { it in modules - "app" }) { "$path 引用了未声明的库模块" }
                }
            }
            return OfflineComposeProject(namespace, appId, min, target, version, value("android.defaultConfig.versionName"),
                external, libraries, tasks.scheduled(), settings.repositoryUrl)
        }
    }
}
