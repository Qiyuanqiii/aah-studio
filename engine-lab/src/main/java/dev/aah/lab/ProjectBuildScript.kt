package dev.aah.lab

import dev.aah.maven.MavenCentralResolver
import java.io.File

internal class BuildTokens(script: String, private val path: String) {
    companion object {
        private val pattern = Regex("""//[^\n]*|/\*|"(?:[^"\\]|\\.)*"|[\w]+|[^\s]""")
    }
    private fun tokenize(script: String): List<MatchResult> = buildList {
        // Ignore a single initial UTF-8 BOM without shifting diagnostics or changing literal contents.
        var cursor = if (script.startsWith('\uFEFF')) 1 else 0
        while (cursor < script.length) {
            val token = pattern.find(script, cursor) ?: break
            cursor = token.range.last + 1
            when {
                token.value == "/*" -> {
                    var depth = 1
                    while (cursor < script.length && depth > 0) {
                        when {
                            script.startsWith("/*", cursor) -> { depth++; cursor += 2 }
                            script.startsWith("*/", cursor) -> { depth--; cursor += 2 }
                            else -> cursor++
                        }
                    }
                    if (depth != 0) {
                        val line = 1 + script.take(token.range.first).count { it == '\n' }
                        throw IllegalArgumentException("$path:$line · 块注释未闭合")
                    }
                }
                !token.value.startsWith("//") && token.value != ";" -> add(token)
            }
        }
    }
    private val tokens = tokenize(script)
    private val source = script
    private var index = 0
    val more get() = index < tokens.size
    fun next(): String = tokens.getOrNull(index)?.value?.also { index++ } ?: reject("配置提前结束")
    fun take(value: String): Boolean {
        if (tokens.getOrNull(index)?.value != value) return false
        index++
        return true
    }
    fun expect(value: String) {
        if (!take(value)) reject("预期 $value，读到 ${tokens.getOrNull(index)?.value ?: "文件结尾"}")
    }
    fun match(source: String) = tokenize(source).forEach { expect(it.value) }
    fun end() { if (more) reject("不支持配置 ${tokens[index].value}") }
    fun reject(message: String, atPreviousToken: Boolean = false): Nothing {
        val token = tokens.getOrNull(if (atPreviousToken) index - 1 else index)
        val offset = token?.range?.first ?: source.length
        val line = 1 + source.take(offset).count { it == '\n' }
        throw IllegalArgumentException("$path:$line · $message")
    }
    fun literal(): String {
        val t = next()
        if (t.length < 2 || t.first() != '"' || t.last() != '"' || '$' in t || '\\' in t) {
            reject("需要字符串字面量，读到 $t", atPreviousToken = true)
        }
        return t.substring(1, t.lastIndex)
    }
    fun argument(): String { expect("("); return literal().also { expect(")") } }
}

internal data class GradleSettings(val modules: Set<String>, val repositoryUrl: String?)

internal fun readGradleSettings(script: String): GradleSettings {
    val input = BuildTokens(script, "settings.gradle.kts")
    input.match("""
        pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
        dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
            repositories { google()
    """)
    val mirror = if (input.take("maven")) {
        input.argument().also { require(it == MavenCentralResolver.ALIYUN_CENTRAL) { "未支持的 Maven Central 镜像 $it" } }
    } else null
    input.match("mavenCentral() } }")
    val names = linkedSetOf<String>()
    var hasRootName = false
    while (input.more) {
        if (!hasRootName && input.take("rootProject")) {
            input.match(".name =")
            input.literal()
            hasRootName = true
            continue
        }
        input.match("include(")
        do {
            val name = input.literal().removePrefix(":")
            require(name.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")) && name !in setOf("gradle","build","buildSrc") && names.add(name)) {
                "需要唯一的顶层模块名，读到 $name"
            }
            if (input.take(")")) break
            input.expect(",")
        } while (!input.take(")"))
    }
    require("app" in names && names.size <= 32) { "工程应包含 :app，最多支持 32 个模块" }
    return GradleSettings(names, mirror)
}

internal class ModuleDependencies {
    val projects = linkedSetOf<String>()
    val maven = linkedSetOf<String>()

    fun read(input: BuildTokens) {
        input.expect("(")
        if (input.take("project")) {
            val module = input.argument()
            require(module.matches(Regex(":[A-Za-z][A-Za-z0-9_-]*"))) { "需要顶层模块路径 $module" }
            projects += module.removePrefix(":")
        } else {
            val coordinate = input.literal()
            addCoordinate(coordinate)
        }
        input.expect(")")
    }
    fun addCoordinate(coordinate: String) {
        require(coordinate.matches(Regex("[A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+:[A-Za-z0-9][A-Za-z0-9_.-]*"))
            && !coordinate.endsWith("-SNAPSHOT", true) && !coordinate.contains(":latest.")) { "需要固定 Maven 版本 $coordinate" }
        maven += coordinate
    }
}

internal class CopyBudget {
    private var bytesLeft = 64L * 1024 * 1024
    private var filesLeft = 4096
    fun reserve(bytes: Long) {
        require(filesLeft > 0 && bytes in 0..bytesLeft) { "Copy 输出超过 64 MiB 或 4096 个文件" }
        filesLeft--
        bytesLeft -= bytes
    }
}

internal data class CopyInputs(val name: String, val from: String, val into: String) {
    fun execute(module: File, budget: CopyBudget = CopyBudget()): Int {
        fun resolve(path: String): File {
            require(path.startsWith("src/main/") && path.split('/').all { it.matches(Regex("[A-Za-z0-9_][A-Za-z0-9._-]*")) }) {
                "Copy 的输入和输出必须位于模块 src/main 下：$path"
            }
            return module.resolve(path).canonicalFile.also { require(it.toPath().startsWith(module.canonicalFile.toPath())) }
        }
        val source = resolve(from)
        val dest = resolve(into)
        require(source.exists()) { "Copy $name 找不到 $from" }
        require(!dest.toPath().startsWith(source.toPath()) && !source.toPath().startsWith(dest.toPath())) { "Copy 输入输出重叠" }
        val files = if (source.isDirectory) source.walkTopDown().filter(File::isFile) else sequenceOf(source)
        var count = 0
        for (file in files) {
            val out = dest.resolve(if (source.isFile) file.name else file.relativeTo(source).path)
            budget.reserve(file.length())
            file.copyTo(out, overwrite = true)
            count++
        }
        return count
    }
}

internal class ProjectTasks {
    private val copies = linkedMapOf<String, CopyInputs>()
    private val preBuild = linkedSetOf<String>()

    fun read(input: BuildTokens) {
        input.expect(".")
        if (input.take("register")) {
            input.match("<Copy>")
            val name = input.argument()
            require(copies.size < 32 && name.matches(Regex("[A-Za-z][A-Za-z0-9_]*")) && name != "preBuild" && name !in copies) { "无效或重复的 Copy 任务 $name" }
            input.expect("{")
            val paths = mutableMapOf<String, String>()
            while (!input.take("}")) {
                val key = input.next()
                require(key in setOf("from", "into") && key !in paths) { "Copy $name 不支持配置 $key" }
                paths[key] = input.argument()
            }
            copies[name] = CopyInputs(name, paths.getValue("from"), paths.getValue("into"))
        } else {
            input.expect("named")
            require(input.argument() == "preBuild") { "仅支持在 preBuild 挂接 Copy 任务" }
            input.expect("{")
            while (!input.take("}")) {
                input.expect("dependsOn")
                preBuild += input.argument()
            }
        }
    }
    fun scheduled(): List<CopyInputs> = preBuild.map { name ->
        requireNotNull(copies[name]) { "preBuild 引用了未定义的 Copy 任务 $name" }
    }
}
