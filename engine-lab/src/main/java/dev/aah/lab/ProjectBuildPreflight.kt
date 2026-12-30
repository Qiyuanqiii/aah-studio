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
private val clauses = Regex("""[，,。；;！？!?\n]|\b(?:but|then)\b""", RegexOption.IGNORE_CASE)
private val noExecution = Regex(
    """只读|只(?:需|要)?(?:改|看|写|检查|分析|解释)|仅(?:修改|改|写|检查|分析)|不要|不用|不必|无需|禁止|暂不|不(?:要再|需|进行|做|跑|构建|编译|打包|执行|运行)|如何|怎么|为何|为什么|解释|是否|能否|""" +
        """\b(?:without|never|no|not|don't|skip|explain|why|how to|how do|read.only|source.only)\b""", RegexOption.IGNORE_CASE)
private val spaces = Regex("""\s+""")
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

internal fun buildRequestText(part: String): String = part.trim().replace(spaces, " ")
    .replace(quotedLabel, "").replace(documentedExample, "").replace("`", "")

// A narrow exception for two standalone instructions, not a general sentence splitter.
// If either side contains options, quoted prose or another instruction, keep the original input.
private val instructionBoundary = Regex("""(?:\.(?=\s)|;|\r?\n)\s*""")
private val restriction = Regex("""(?:do not|don't) (.+)""", RegexOption.IGNORE_CASE)
private val fileEdit = Regex(
    """(?:edit|change|modify) (?:the )?(?:[\w/-]+/)?(?:(?:build|settings)\.gradle(?:\.kts)?|gradle\.properties|README(?:\.md)?)""",
    RegexOption.IGNORE_CASE,
)
private val plainBuildAction = Regex(
    """(?i:run) (?:(?i:(?:the )?tests)|(?:\./gradlew )?(:[A-Za-z][A-Za-z0-9_-]{0,63}:(?:test|build)))|""" +
        """(?i:build (?:the |this )?(?:app|project))""",
)

// A match is affirmative even when its module is named "no-op". A null target means the default build.
internal class PreflightBuildInstruction(val target: String?)

internal fun certifiedPreflightBuild(task: String): PreflightBuildInstruction? {
    if (task.length > 512) return null
    val pair = instructionBoundary.split(task.trim().removeSuffix("."), limit = 3)
    if (pair.size != 2) return null
    for (i in pair.indices) {
        val negative = restriction.matchEntire(pair[i].trim())?.groupValues?.get(1) ?: continue
        val action = plainBuildAction.matchEntire(pair[1 - i].trim()) ?: continue
        val target = action.groups[1]?.value
        if (fileEdit.matches(negative)) return PreflightBuildInstruction(target)
        val excluded = plainBuildAction.matchEntire(negative)?.groups?.get(1)?.value ?: continue
        // Gradle accepts project and task abbreviations. Don't infer independence from different spellings.
        // Only certify "don't run :A:build; run :B:test" with different initial letters in A and B.
        if (target != null && excluded.endsWith(":build") && target.endsWith(":test") &&
            !excluded[1].equals(target[1], ignoreCase = true)) return PreflightBuildInstruction(target)
    }
    return null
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
    if (certifiedPreflightBuild(task) != null) return true
    return clauses.split(task).any { part ->
        val text = buildRequestText(part)
        !noExecution.containsMatchIn(text) && (buildDelivery.containsMatchIn(text) || runTests.containsMatchIn(text) ||
            gradleTask.containsMatchIn(text) || englishAction.containsMatchIn(text))
    }
}

internal fun StudioTaskRecord.checkBuildPrerequisites(result: ProjectBuildPreflight, report: (String) -> Unit) {
    if (result.blocked || result.unindexed.isNotEmpty() || run?.kind == RunKind.BUILD) report("构建预检 · ${result.summary}")
    if (result.blocked && needsProjectBuild()) result.requireBuild()
}
