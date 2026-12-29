package dev.aah.lab

import java.net.URI
import java.net.URISyntaxException
import java.util.Properties
import kotlinx.coroutines.CancellationException

/** A local prerequisite check, not a successful build, test result or approval. */
internal data class ProjectBuildPreflight(
    val title: String,
    val nextStep: String,
    val blocked: Boolean = true,
    val showSetup: Boolean = false,
    val checkedGradle: String? = null,
    val unindexed: List<String> = emptyList(), // Local dialog only. Never include coordinates in summary.
) {
    val summary get() = "$title。$nextStep"

    fun requireBuild() {
        if (blocked) throw TaskHold(RunPhase.REVIEW, "构建预检 · $summary 处理后可在工程工具中重新预检，再核对并继续。")
    }

    companion object {
        val builtIn = ProjectBuildPreflight("未发现 Gradle Wrapper",
            "本机使用内置 Kotlin / Java / Compose 编译器，无需安装独立构建器。实际支持范围由工程配置决定。", blocked = false)
        val unknown = ProjectBuildPreflight("无法核实 Gradle 构建器状态",
            "请确认已安装与 AAH 配套的新版构建器，打开一次后重试。未核实工具链或离线依赖。")
        val unreadable = ProjectBuildPreflight("无法核实工程的 Gradle 版本",
            "请检查工程目录授权和 gradle/wrapper/gradle-wrapper.properties 中的 distributionUrl。")
    }
}

internal enum class WorkerInstall { MISSING, SIGNATURE_MISMATCH, VERIFIED, UNKNOWN }

/** Versioned, read-only response from the worker. No project or archive contents cross this API. */
internal data class WorkerReadiness(
    val version: Int, val gradleVersion: String?, val toolchain: String?, val dependencies: String?,
)

private val distribution = Regex("""gradle-([0-9][A-Za-z0-9.-]{0,47})-(?:bin|all)\.zip""")
private val gradleVersion = Regex("""[0-9]{1,4}(?:\.[0-9]{1,5}){1,3}(?:-(?:rc|milestone)-[0-9]{1,5})?""")

// Follow GradleBuild.checkWrapperVersion, but only display recognizable versions. Never fetch,
// log or forward the distribution URL or an arbitrary project-supplied filename.
private fun requestedGradleVersion(text: String): String? = try {
    val properties = Properties().apply { load(text.reader()) }
    val file = URI(properties.getProperty("distributionUrl").orEmpty()).path?.substringAfterLast('/').orEmpty()
    distribution.matchEntire(file)?.groupValues?.get(1)?.takeIf(gradleVersion::matches)
} catch (_: URISyntaxException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

internal fun checkGradleBuild(
    install: WorkerInstall,
    readiness: () -> WorkerReadiness?,
    wrapper: () -> String?,
): ProjectBuildPreflight {
    when (install) {
        WorkerInstall.MISSING -> return ProjectBuildPreflight("未安装 Gradle 构建器",
            "请安装与 AAH 同签名、包含工具链的「AAH Gradle 构建」，并在其中导入本工程的离线依赖 ZIP。")
        WorkerInstall.SIGNATURE_MISMATCH -> return ProjectBuildPreflight("Gradle 构建器与 AAH 签名不一致",
            "请使用与当前 AAH 配套且同签名的构建器。不会把工程交给此安装包。")
        WorkerInstall.UNKNOWN -> return ProjectBuildPreflight.unknown
        WorkerInstall.VERIFIED -> Unit
    }
    val state = try {
        readiness()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    if (state?.version != 1) return ProjectBuildPreflight.unknown
    when (state.toolchain) {
        "missing" -> return ProjectBuildPreflight("构建器缺少 Gradle 工具链", "请安装包含完整工具链的同签名构建器。")
        "invalid" -> return ProjectBuildPreflight("Gradle 工具链损坏或不兼容", "请换用包含匹配工具链的同签名构建器。")
        "present" -> Unit
        else -> return ProjectBuildPreflight.unknown
    }
    val installed = state.gradleVersion?.takeIf(gradleVersion::matches) ?: return ProjectBuildPreflight.unknown
    val requested = try {
        wrapper()?.let(::requestedGradleVersion)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    } ?: return ProjectBuildPreflight.unreadable
    if (requested != installed) return ProjectBuildPreflight("工程需要 Gradle $requested，构建器为 $installed",
        "请使用支持 Gradle $requested 的同签名构建器，或先确认工程兼容性再调整 Wrapper。")
    return when (state.dependencies) {
        "missing" -> ProjectBuildPreflight("尚未导入离线依赖",
            "请打开「AAH Gradle 构建」，导入为此工程准备的 Gradle $installed 离线依赖 ZIP。", showSetup = true)
        "invalid" -> ProjectBuildPreflight("离线依赖包损坏或不兼容",
            "请在「AAH Gradle 构建」中重新导入匹配 Gradle $installed 的离线依赖 ZIP。", showSetup = true)
        "present" -> ProjectBuildPreflight("Gradle $installed 与工程声明一致",
            "已检测到工具链和离线依赖包。无法静态确认项目所需的全部依赖，仍需在构建器中确认并实际运行。", blocked = false, checkedGradle = installed)
        else -> ProjectBuildPreflight.unknown
    }
}

// Before the model creates a plan we have only the user's request. Recognize explicit build
// actions, never bare mentions of Gradle scripts, test sources or an existing APK. Ambiguous
// requests may still edit the project; every actual build is checked again at dispatch.
// A prose period is attached to its preceding word, unlike the path arguments `.`, `..`,
// `../.` and `--project-dir=.`. Filenames and inline abbreviations also stay intact.
private val clauses = Regex(
    """[，,。；;！？!?\r\n]|(?<!\S)(?:but|then)(?=\s|$)|""" +
        // Beside punctuation, require a following action, not a task operand in a path or option.
        """(?<![^\s(（—–])(?:but|then)[\s(（—–]+(?=(?:please\s+)?(?:run|execute|build|compile|assemble|package|test)\b|(?:\./)?gradlew?\b)|""" +
        """(?<=[^\s./\\=])(?<!\be\.g)(?<!\bi\.e)(?<!\bvs)(?<!\betc)\.(?=\s|$)""",
    RegexOption.IGNORE_CASE,
)
private val noExecution = Regex(
    """只读|只(?:需|要)?(?:改|看|写|检查|分析|解释)|仅(?:修改|改|写|检查|分析)|不要|不用|不必|无需|禁止|暂不|不(?:要再|需|进行|做|跑|构建|编译|打包|执行|运行)|如何|怎么|为何|为什么|解释|是否|能否|""" +
        // A word in an option, assignment, task or path is not prose (e.g. --no-daemon or :skip:test).
        """(?<![-./\\:=])\b(?:without|never|no|not|don['’]t|skip|explain|why|how to|how do|read[ -]only|source[ -]only)\b(?![-./\\:=]\w)""",
    RegexOption.IGNORE_CASE,
)
private val spaces = Regex("""\s+""")
private val followUpAfterQuote = Regex("""\s+(?=(?:Run|Execute|Build|Compile|Assemble|Test|Please)\b|运行|执行|构建|编译)""")
private val gradleArgument = Regex("""(?<!\S)(?:--project-dir(?:=|\s+)|-p(?:=|\s+)?|-[DP][\w.-]+=)(\S+)""")
// Unquote only a complete shell token that identifies a Gradle executable or task.
private val quotedGradleToken = Regex(
    """(?<!\S)(["'])(?:(?:[^"'\r\n]*[/\\])?(gradlew?(?:\.bat)?)|((?::[\w.-]+)+))\1(?=$|[\s.,;!?)，。；！？）])""", RegexOption.IGNORE_CASE)
private val quotedLabel = Regex("""(?:改为|改成|换成|文案为?|显示|标题为?)\s*["“‘「][^"”’」]*["”’」]""")
// Only strip a quoted command being edited as documentation, not a later execution request.
private val documentedExample = Regex(
    """(?:更新|修改|补充|修正|完善) ?(?:README(?:\.md)?|文档|说明)(?:中|里)?的? ?[`“"‘][^`”"’\n]{1,256}[`”"’] ?的?(?:命令|示例|例子|用法)|""" +
        """\b(?:update|edit|fix|revise) (?:the )?(?:README(?:\.md)?|docs?|documentation) (?:example|sample) (?:for |of )?`[^`\n]{1,256}`""",
    RegexOption.IGNORE_CASE,
)
private val buildDelivery = Regex(
    """(?:构建|编译|打包)(?:一下|一次|出(?!错)|并|后|$| ?(?:此|当前|整个|这个|本)? ?(?:应用|工程|项目|安卓|Android|App\b)(?!图标|文案|说明|脚本|配置))|""" +
        """(?:构建|编译|打包|生成|交付|导出|给我|提供|产出|做成|打个) ?(?:一个|个|成)? ?(?:(?:可安装的?|Debug|Release|最新的?) ?){0,2}(?:APK|安装包)|""" +
        """打(?:一个|个)? ?(?:debug|release)? ?包(?:$|吧|给)|测试(?:这个|当前|整个|此|本)(?:项目|工程)""",
    RegexOption.IGNORE_CASE,
)
private val runTests = Regex("""(?:运行|执行|跑)(?:一次|一下|下|一遍|所有|全部|工程|项目|单元|自动化|回归|集成|本地| |JUnit|Gradle){0,6}测试""", RegexOption.IGNORE_CASE)
private val gradleTask = Regex(
    """(?:^|(?:运行|执行|跑)(?:(?:工程|项目)中?的)?|\brun\b|\bgradlew?(?:\.bat)?) ?(?::[\w.-]+){0,12}:(?:test|build|assemble|assemble(?:debug|release)|test(?:debug|release)unittest)\b|""" +
        """\bgradlew?(?:\.bat)? (?:build|test|assemble(?:debug|release)?)\b""", RegexOption.IGNORE_CASE)
private val englishAction = Regex(
    """\b(?:build|compile|assemble|package|test) (?:(?:the|a|an|this|android|debug|release) ){0,4}(?:apk|project|app)\b(?! (?:icon|instructions)\b)|""" +
        """\b(?:run|execute) (?:(?:the|all|unit|project|junit|gradle) ){0,4}tests?\b|""" +
        """^(?:please )?(?:build|compile|assemble)(?: and\b|[.]?$)""", RegexOption.IGNORE_CASE)

internal fun buildRequestText(part: String, allowBareQuoted: Boolean = true): String = part.trim().replace(spaces, " ")
    .replace(quotedLabel, "").replace(documentedExample, "").replace("`", "")
    .withoutGradleArgumentValues().withRequestedGradleTokens(allowBareQuoted)

// Quoted names are data by default, not commands. Expose shell quoting only within the
// leading invocation, not in a README example or prose following a genuine command.
private val leadingGradleInvocation = Regex(
    """(?:^\s*|(?<!\S)and\s+(?=(?:please\s+)?(?:run|execute)\b))(?:((?:(?:can|could|would)\s+you\s+)?(?:please\s+)?(?:run|execute)\b|(?:请(?:帮我)?|帮我)?(?:运行|执行|跑))\s*[:：]?\s*)?""" +
        """(?:(?:[^\s"']*[/\\])?gradlew?(?:\.bat)?|(?::[\w.-]+)+)(?=\s|$)""", RegexOption.IGNORE_CASE)
private val gradleOperand = Regex("""\s+(?:[-:]\S+|_+|build|test|assemble(?:debug|release)?)(?=\s|$)""", RegexOption.IGNORE_CASE)

private fun String.withRequestedGradleTokens(allowBare: Boolean): String {
    val tokens = quotedGradleToken.findAll(this).toList()
    if (tokens.isEmpty()) return this
    val view = toCharArray()
    for (token in tokens) {
        val name = (token.groups[2] ?: token.groups[3]!!).range
        view.fill(' ', token.range.first, name.first)
        view.fill(' ', name.last + 1, token.range.last + 1)
    }
    val candidate = view.concatToString().outsideBuildQuotes()
    val executable = BooleanArray(length)
    for (start in leadingGradleInvocation.findAll(candidate)) {
        var end = start.range.last
        while (true) end = gradleOperand.matchAt(candidate, end + 1)?.range?.last ?: break
        // Without an execution verb, accept only a standalone command, not the quoted
        // subject of a sentence or a comma-separated example in a documentation request.
        if (start.groups[1] != null || allowBare && candidate.substring(end + 1).isBlank()) {
            executable.fill(true, start.range.first, end + 1)
        }
    }
    for (token in tokens) {
        val name = (token.groups[2] ?: token.groups[3]!!).range
        if (!executable[name.first]) view.fill(' ', token.range.first, token.range.last + 1)
    }
    return view.concatToString().trim().replace(spaces, " ")
}

private fun Char?.isEnglishWordChar() = this != null && (this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9')

// Pair each possible opener with the next compatible closer. Looking backwards keeps
// unmatched marks literal without repeatedly rescanning the rest of a long request.
private fun String.buildQuoteEnds(): Map<Int, Int> {
    val ends = mutableMapOf<Int, Int>()
    val next = mutableMapOf<Int, Int>()
    var i = length
    while (i > 0) {
        val end = i
        val c = this[--i]
        if (c !in "'\"`“”‘’「」『』") continue
        if (c == '`') {
            while (i > 0 && this[i - 1] == c) i--
        } else {
            var slashes = i
            while (slashes > 0 && this[slashes - 1] == '\\') slashes--
            if ((i - slashes) % 2 == 1) continue
        }
        val left = getOrNull(i - 1)
        val right = getOrNull(end)
        val close = when (c) {
            '“' -> '”'; '‘' -> '’'; '「' -> '」'; '『' -> '』'; else -> c
        }
        val key = if (c == '`') -(end - i) else close.code // Markdown delimiters must be equal in width.
        val opens = when (c) {
            '"' -> left?.isDigit() != true // A 6" screen, even if another quote follows later.
            '\'' -> !left.isEnglishWordChar()
            else -> c == '`' || close != c
        }
        if (opens) next[key]?.let { ends[i] = it }
        val apostrophe = (c == '\'' || c == '’') && left.isEnglishWordChar() && right.isEnglishWordChar()
        if (close == c && !apostrophe) next[key] = end
    }
    return ends
}

// Find boundaries in a same-length view; a matched quote (including a Markdown fence)
// stays with its instruction, while an unmatched mark cannot hide a later instruction.
private fun String.outsideBuildQuotes(): String {
    val ends = buildQuoteEnds()
    if (ends.isEmpty()) return this
    val view = toCharArray()
    var i = 0
    while (i < length) {
        val start = i++
        val end = ends[start] ?: continue
        var before = start
        while (before > 0 && this[before - 1].isWhitespace()) before--
        if (getOrNull(before - 1) == ':' || getOrNull(before - 1) == '：') view.fill('_', before, start)
        view.fill('_', start, end)
        var close = end - 1
        if (this[close] == '`') while (close > start && this[close - 1] == '`') close--
        if (getOrNull(close - 1)?.let { it in ".!?。！？" } == true && followUpAfterQuote.matchesAt(this, end)) {
            view[end] = ';'
        }
        i = end
    }
    return view.concatToString()
}

// A project-directory operand or Gradle property value is data, even when it contains
// spaces, the word "not", a semicolon, or something that looks like another module.
private fun String.withoutGradleArgumentValues(): String {
    if ('-' !in this) return this
    val text = toCharArray()
    for (match in gradleArgument.findAll(outsideBuildQuotes())) {
        val value = match.groups[1]!!.range
        val operand = substring(value)
        val unquoted = when (operand.first()) {
            '\'', '"' -> operand.removeSurrounding(operand.first().toString())
            else -> operand
        }
        val currentDirectory = match.isProjectDirectory() && unquoted in setOf(".", "./", ".\\")
        if (currentDirectory) text.fill(' ', match.range.first, value.last + 1) // Same as omitting -p .
        else text.fill('_', value.first, value.last + 1)
    }
    return text.concatToString().replace(spaces, " ").trim()
}

private fun MatchResult.isProjectDirectory() = value.startsWith("-p") || value.startsWith("--project-dir")
// Direct cache reads are rooted in the current tree. Proven current-directory options were
// removed above. A remaining directory operand cannot establish which module to inspect.
private val quotedDirectoryOption = Regex("""(?<!\S)(["'])(?:--project-dir(?:=[^"']*)?|-p[^"']*)\1(?=\s|$)""")
internal fun String.hasUnresolvedGradleDirectory(): Boolean = "-p" in this &&
    (gradleArgument.findAll(outsideBuildQuotes()).any { it.isProjectDirectory() } || quotedDirectoryOption.containsMatchIn(this))

// Do not split on the gradlew token before determining whether the enclosing instruction is negated.
private fun rawBuildClauses(task: String): Sequence<String> = sequence {
    var start = 0
    val outside = task.outsideBuildQuotes()
    val operands = gradleArgument.findAll(outside).map { it.groups[1]!!.range }.iterator()
    var operand = if (operands.hasNext()) operands.next() else null
    for (boundary in clauses.findAll(outside)) {
        val at = boundary.range.first
        while (operand != null && operand.last < at) operand = if (operands.hasNext()) operands.next() else null
        if (operand != null && at in operand && outside[at].isLetter()) continue
        yield(task.substring(start, boundary.range.first))
        start = boundary.range.last + 1
    }
    yield(task.substring(start))
}

private fun String.requestsBuildAction() = buildDelivery.containsMatchIn(this) || runTests.containsMatchIn(this) ||
    gradleTask.containsMatchIn(this) || englishAction.containsMatchIn(this)

internal fun buildActionClauses(task: String): Sequence<String> = sequence {
    var allowBareQuoted = true
    for (part in rawBuildClauses(task)) {
        if (part.isBlank()) continue
        val text = buildRequestText(part, allowBareQuoted)
        val active = text.isNotBlank() && !noExecution.containsMatchIn(text)
        if (active) yield(text)
        allowBareQuoted = active && text.requestsBuildAction()
    }
}

internal fun StudioTaskRecord.needsProjectBuild(): Boolean {
    val current = run ?: return false
    if (current.kind == RunKind.BUILD) return true
    if (current.kind != RunKind.MODEL) return false
    if (current.fact("needsTests") == "true" && current.fact("tests").isNullOrBlank()) return true
    if (current.fact("version") != null) return false // Resume installation/verification of an existing artifact.
    when (current.fact("goal")) {
        "apk", "install", "verify" -> return true
        "source", "files" -> return false
    }
    return buildActionClauses(task).any { it.requestsBuildAction() }
}

internal fun StudioTaskRecord.checkBuildPrerequisites(result: ProjectBuildPreflight, report: (String) -> Unit) {
    if (result.blocked || result.unindexed.isNotEmpty() || run?.kind == RunKind.BUILD) report("构建预检 · ${result.summary}")
    if (result.blocked && needsProjectBuild()) result.requireBuild()
}
