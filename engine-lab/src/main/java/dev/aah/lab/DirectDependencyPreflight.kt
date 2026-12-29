package dev.aah.lab

import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

// This check never evaluates a build script. Look only for simple, literal Maven dependencies
// in the selected module. An index hit is not proof of resolution (variants, POMs, plugins...).
private val taskPath = Regex(""":(?:([A-Za-z][A-Za-z0-9_-]{0,63}):)?(assemble(?:Debug|Release)?|build|test(?:DebugUnitTest|ReleaseUnitTest)?)""")
private val namedTask = Regex("""(?<![\w:-])(?::[A-Za-z][A-Za-z0-9_-]{0,63}){1,6}(?![\w:-])""")
private val bareGradleTask = Regex("""\bgradlew?(?:\.bat)?\s+([A-Za-z][A-Za-z0-9_-]{0,63})\b""")
private val commandBoundary = Regex("""&&|\|\||[;,，。；！？]|(?<!\S)then(?=\s)|(?=(?<![\w:-])gradlew?(?:\.bat)?\s)""", RegexOption.IGNORE_CASE)
// A task exclusion changes the graph and its argument is not another requested task.
private const val exclusionSegment = """[A-Za-z][\w-]*(?:\.[\w-]+)*"""
private val excludedTask = Regex(
    """(?<!\S)(?:-x(?:=|\s*)|--exclude-task(?:=|\s+))(:?(?:$exclusionSegment:)*$exclusionSegment)""" +
        """(?=$|[\s,;!?，。；！？、]|\.(?=\s|$))""")
// A narrow hint, not a Gradle interpreter: only the single built-in Java/Java Library plugin.
private val javaPlugin = Regex("""^\s*plugins\s*\{\s*(?:java|`java-library`|id\s*(?:\(\s*(["'])(?:java|java-library)\1\s*\)|\s+(["'])(?:java|java-library)\2))\s*;?\s*}""")
private val conditional = Regex("""\b(?:if|else|when|switch|for|while)\b""")
private val unsupportedResolution = Regex(
    """\b(?:dependencySubstitution|resolutionStrategy|includeBuild|projectDir|buildFileName|mavenLocal|flatDir|exclusiveContent|useTarget|eachDependency|maven)\b""")
private val dependenciesStart = Regex("""dependencies\s*\{(.*)""")
private val literal = Regex(
    """(api|implementation|testImplementation)(?:\s*\(\s*|\s+)(["'])([A-Za-z0-9_][A-Za-z0-9_.-]{0,99}:[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}:[0-9][A-Za-z0-9_.-]{0,63})\2\s*\)?\s*;?""")
private val quotedString = Regex(""""[^"]*"|'[^']*'""")

/** null selects the app's default build; an empty list deliberately skips the optional lookup. */
internal fun StudioTaskRecord.dependencyTasks(hasApp: () -> Boolean): List<String>? {
    if (!needsProjectBuild()) return emptyList()
    if (run?.kind == RunKind.BUILD) return null
    val selected = mutableListOf<String>()
    var explicit = false
    val defaultPrefix by lazy {
        try {
            if (hasApp()) ":app:" else ":"
        } catch (_: IOException) {
            null // An optional lookup cannot decide whether the excluded path is in scope.
        }
    }
    val commands = buildActionClauses(task).flatMap(commandBoundary::splitToSequence)
    for (request in commands) {
        if (request.hasUnresolvedGradleDirectory()) {
            explicit = true // An empty selection must not fall back to the current app.
            continue
        }
        val exclusions = excludedTask.findAll(request).map {
            val path = it.groupValues[1]
            if (':' in path) ":" + path.removePrefix(":") else path
        }.toSet()
        val command = if (exclusions.isEmpty()) request else excludedTask.replace(request, " ")
        val bare = bareGradleTask.find(command)?.groupValues?.get(1)
        val targets = listOfNotNull(bare).asSequence() + namedTask.findAll(command).map { it.value }
        if (exclusions.isNotEmpty()) explicit = true
        for (target in targets) {
            explicit = true
            val leaf = target.substringAfterLast(':')
            if (leaf in exclusions) continue
            val absolute = if (target.startsWith(':') || exclusions.none { ':' in it }) target
                else (defaultPrefix ?: return emptyList()) + target
            if (absolute in exclusions) continue
            // The optional cache lookup still needs production dependencies when the graph changes.
            selected += if (leaf == "build" && exclusions.isNotEmpty()) absolute.removeSuffix("build") + "assemble" else absolute
            if (selected.size > 8) return emptyList()
        }
    }
    return selected.takeIf { explicit }
}

internal data class DirectCacheReport(
    val version: Int, val gradle: String?, val state: String?, val missing: List<String>?,
)

private fun dependencyCoordinates(text: String, tests: Boolean): List<String> {
    if ("/*" in text || "\"\"\"" in text || "'''" in text || unsupportedResolution.containsMatchIn(text)) return emptyList()
    val found = mutableSetOf<String>()
    var depth = 0
    var dependencies = false
    for (raw in text.lineSequence()) {
        val line = raw.substringBefore("//").trim()
        val body = quotedString.replace(raw, "").substringBefore("//")
        val open = if (depth == 0) dependenciesStart.matchEntire(line) else null
        if (open != null) dependencies = true
        if (dependencies && conditional.containsMatchIn(body)) return emptyList()
        if (open != null || dependencies && depth == 1) {
            val declaration = (open?.groupValues?.get(1) ?: line).removeSuffix("}").trim()
            val groups = literal.matchEntire(declaration)?.groupValues
            if (groups != null && (tests || groups[1] != "testImplementation")) {
                val coordinate = groups[3]
                if (!coordinate.endsWith("-SNAPSHOT", ignoreCase = true)) found += coordinate
            }
        }
        depth += body.count { it == '{' } - body.count { it == '}' }
        if (depth < 0) return emptyList()
        if (depth == 0) dependencies = false
    }
    return if (depth == 0) found.take(64) else emptyList()
}

private fun sha256(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal fun ProjectBuildPreflight.checkDirectDependencies(
    tasks: List<String>?,
    hasApp: () -> Boolean,
    read: (String) -> String?,
    probe: (List<String>) -> DirectCacheReport?,
): ProjectBuildPreflight {
    if (blocked || tasks?.isEmpty() == true) return this
    try {
        if (tasks != null && tasks.size > 8) return this
        val targets = tasks?.map { task ->
            val absolute = if (task.startsWith(':')) task else if (hasApp()) ":app:$task" else ":$task"
            taskPath.matchEntire(absolute)?.groupValues ?: return this
        }
        val module = if (targets == null) {
            if (hasApp()) "app" else ""
        } else targets.map { it[1] }.distinct().singleOrNull() ?: return this
        val tests = targets?.any { it[2].startsWith("test") } ?: (module == "app")
        val path = if (module.isEmpty()) "build.gradle" else "$module/build.gradle"
        val script = read(path) ?: read("$path.kts") ?: return this
        val required = dependencyCoordinates(script, tests)
        // A Java build normally runs check -> test. No test sources or a customized lifecycle
        // can skip resolution, so coordinates inferred from build alone must never hold the task.
        val javaBuild = !tests && targets?.any { it[2] == "build" } == true &&
            javaPlugin.containsMatchIn(script.lineSequence().dropWhile { it.trimStart().startsWith("//") || it.isBlank() }
                .joinToString("\n"))
        val coordinates = if (javaBuild) (required + dependencyCoordinates(script, true)).distinct().take(64) else required
        if (coordinates.isEmpty()) return this
        // Composite builds and local substitutions may satisfy a dependency outside files-2.1.
        val settings = read("settings.gradle") ?: read("settings.gradle.kts")
        if (settings != null && unsupportedResolution.containsMatchIn(settings)) return this
        if (module.isNotEmpty()) {
            val root = read("build.gradle") ?: read("build.gradle.kts")
            if (root != null && unsupportedResolution.containsMatchIn(root)) return this
        }
        val keys = coordinates.associateBy(::sha256)
        val reply = probe(keys.keys.toList()) ?: return this
        if (reply.version != 1 || reply.gradle == null || reply.gradle != checkedGradle) return this
        if (reply.state == "missing" || reply.state == "invalid") {
            if (required.isEmpty()) return this // An advisory-only lookup cannot establish a build prerequisite.
            return ProjectBuildPreflight("离线依赖包已变更或不可用",
                "请重新检查并导入与工程匹配的离线依赖 ZIP。", showSetup = true)
        }
        val absent = reply.missing ?: return this
        if (reply.state != "present" || absent.size !in 1..keys.size ||
            absent.distinct().size != absent.size || absent.any { it !in keys }) return this
        val misses = absent.map { keys.getValue(it) }
        val requiredMisses = misses.filter { it in required }
        if (requiredMisses.isEmpty()) return copy(
            title = "离线缓存未找到 ${misses.size} 项测试依赖",
            nextStep = "Java build 通常包含测试。如果本次需要编译或运行测试，请导入匹配的离线依赖 ZIP；仍可继续，由 Gradle 判断。",
            showSetup = true, unindexed = misses,
        )
        return ProjectBuildPreflight("离线缓存未找到 ${requiredMisses.size} 项直接依赖",
            "请在构建器中导入按相同工程和 Gradle 任务准备的离线依赖 ZIP。实际解析仍以构建为准。",
            showSetup = true, unindexed = requiredMisses)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        return this // An optional script or repository entry could not be inspected.
    } catch (_: RuntimeException) {
        return this // Older workers may not implement the optional cache index.
    }
}
