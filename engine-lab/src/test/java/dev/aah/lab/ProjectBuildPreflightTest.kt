package dev.aah.lab

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class ProjectBuildPreflightTest {
    private val ok = WorkerReadiness(1, "8.11.1", "present", "present")
    private val declaration = "distributionUrl=https\\://example.invalid/dist/gradle-8.11.1-bin.zip"
    private fun check(state: WorkerReadiness?, text: String? = declaration) =
        checkGradleBuild(WorkerInstall.VERIFIED, { state }, { text })

    private fun record(task: String, kind: RunKind = RunKind.MODEL, mode: ApprovalMode = ApprovalMode.AUTO) =
        StudioTaskRecord(StudioTaskScope(TaskMode.PROJECT, null, "", ""), task, run = StudioRun(kind, "example", mode))

    @Test fun missingWrongSignerAndUnverifiedWorkersDoNotReceiveAQuery() {
        val statuses = listOf(WorkerInstall.MISSING, WorkerInstall.SIGNATURE_MISMATCH, WorkerInstall.UNKNOWN)
        var calls = 0
        val results = statuses.map { install ->
            checkGradleBuild(install, { calls++; ok }, { calls++; declaration })
        }
        assertEquals(0, calls)
        assertTrue(results.all { it.blocked && !it.showSetup })
        assertTrue("未安装" in results[0].title)
        assertTrue("签名不一致" in results[1].title)
        assertEquals(ProjectBuildPreflight.unknown, results[2])
    }

    @Test fun oldUnavailableOrUntrustedResponsesNeverPretendAnArchiveIsMissingOrReady() {
        for (state in listOf(null, ok.copy(version = 2), ok.copy(version = 0, dependencies = "missing"),
            ok.copy(toolchain = null), ok.copy(toolchain = "unknown"), ok.copy(dependencies = "unknown"),
            ok.copy(dependencies = null), ok.copy(dependencies = "unexpected"), ok.copy(gradleVersion = null))) {
            assertEquals(ProjectBuildPreflight.unknown, check(state))
        }
        assertEquals(ProjectBuildPreflight.unknown, checkGradleBuild(WorkerInstall.VERIFIED,
            { throw IllegalArgumentException("legacy worker") }, { declaration }))
        assertThrows(CancellationException::class.java) {
            checkGradleBuild(WorkerInstall.VERIFIED, { throw CancellationException() }, { declaration })
        }
    }

    @Test fun explicitPackageFailuresHaveSpecificActionsButPresenceDoesNotCertifyDynamicDependencies() {
        for (issue in listOf("missing", "invalid")) {
            val toolchain = check(ok.copy(toolchain = issue))
            assertTrue(toolchain.blocked && !toolchain.showSetup && "工具链" in toolchain.title)
            val dependencies = check(ok.copy(dependencies = issue))
            assertTrue(dependencies.blocked && dependencies.showSetup)
            assertTrue("依赖" in dependencies.title && "导入" in dependencies.nextStep)
        }
        assertNotEquals(check(ok.copy(dependencies = "missing")), check(ok.copy(dependencies = "invalid")))
        assertFalse(check(ok).blocked)
        assertTrue("无法静态确认" in check(ok).nextStep)
    }

    @Test fun wrapperMustBeCompleteAndMatchTheInstalledDistributionWithoutExposingTheUrl() {
        val declared = declaration.replace("-bin.zip", "-all.zip?download=private")
        assertFalse(check(ok, declared).blocked)
        val newer = "distributionUrl=https\\://example.invalid/private/gradle-9.0.0-bin.zip?token=unused"
        val mismatch = check(ok, "$declared\n$newer")
        assertTrue(mismatch.blocked && "9.0.0" in mismatch.title && "8.11.1" in mismatch.title)
        assertFalse("private" in mismatch.summary || "token" in mismatch.summary)
        assertFalse(check(ok.copy(gradleVersion = "9.0.0"), newer).blocked)
        for (input in listOf(null, "", "distributionUrl=invalid url", declaration.replace("8.11.1", "8private"),
            "distributionUrl=\\uZZZZ")) {
            assertEquals(ProjectBuildPreflight.unreadable, check(ok, input))
        }
    }

    @Test fun aConfirmedBuildStopsBeforeTheFirstRequestForEveryApprovalMode() {
        val missing = check(ok.copy(dependencies = "missing"))
        for (mode in ApprovalMode.entries) {
            for (task in listOf("构建 APK", "编译当前项目", "请修改后交付 APK", "运行全部单元测试", "请跑测试",
                "给我一个可安装的 APK", "执行 :app:testDebugUnitTest", "Build this app", "run the tests", "./gradlew build")) {
                val work = record(task, mode = mode)
                var requests = 0
                val logs = mutableListOf<String>()
                val hold = assertThrows(TaskHold::class.java) {
                    work.checkBuildPrerequisites(missing, logs::add)
                    requests++
                }
                assertEquals(0, requests)
                assertEquals(0, work.run!!.requests)
                assertEquals(mode, work.run.approval)
                assertEquals(RunPhase.REVIEW, hold.phase)
                assertTrue("离线依赖" in logs.single() && "导入" in hold.message.orEmpty())
            }
        }
    }

    @Test fun explicitTasksAndQuotedUiLabelsDoNotHaveTheSameEffect() {
        for (task in listOf("仅运行 `:core:test` 中的 `CounterTest`，失败时查看日志", "帮我打包个 APK",
            "改完运行 ./gradlew :app:test", "build the APK and run :core:test", "运行 Gradle 测试",
            "帮我打一个 debug 包，我要装到平板上验收。", "打个 release 包", "打个包", "点击‘构建 APK’并运行",
            "帮我打包一个 APK", "打包一个可安装的 APK", "构建一个 debug APK", "编译一个 APK",
            "修改后跑下单元测试", "仅运行工程中的 :core:test", "编译并测试", "测试这个项目", "test the project", "Run Gradle tests", "打包成安装包")) {
            assertTrue(task, record(task).needsProjectBuild())
        }
        for (task in listOf("解释 :core:test 的作用", "只写测试，不要运行", "如何运行测试",
            "把按钮文案改为“构建 APK”，其他都别改。", "改按钮文案为“构建 APK”", "检查构建日志", "Review APK packaging",
            "帮我构建应用图标", "修复编译出错的原因", "Fix build the app instructions",
            "生成 HTML", "不需要构建 APK", "运行" + "一次".repeat(8000) + "测试")) {
            assertFalse(task.take(80), record(task).needsProjectBuild())
        }
    }

    @Test fun documentationExamplesAreNotRequestsToRunGradle() {
        for (text in listOf("更新文档中 `./gradlew :app:assembleDebug` 的例子", "补充 README.md 里的 `:core:test` 命令示例",
            "修正说明中的“构建 APK”示例", "Update the README example for `./gradlew :app:assembleDebug`")) {
            assertFalse(text, record(text).needsProjectBuild())
        }
        val followUp = "Update the README example for `./gradlew :app:assembleDebug`, then run `:core:test`"
        assertFalse(":app:" in buildRequestText(followUp))
        assertTrue(":core:test" in buildRequestText(followUp))
        for (text in listOf(followUp, "Update the README, then run ./gradlew :app:assembleDebug",
            "更新说明，然后执行 :app:assembleDebug", "更新文档中 `./gradlew :app:assembleDebug` 的例子并运行 :core:test")) {
            assertTrue(text, record(text).needsProjectBuild())
        }
    }

    @Test fun manualBuildAndResumedDeliverablesAreCheckedWithoutGuessingFromTheTaskTitle() {
        val run = record("继续")
        val state = run.run!!
        val blocked = ProjectBuildPreflight.unknown
        assertThrows(TaskHold::class.java) {
            record("手动操作", RunKind.BUILD).checkBuildPrerequisites(blocked) {}
        }
        for (goal in listOf("apk", "install", "verify")) {
            val delivery = run.copy(run = state.withFacts("goal" to goal))
            assertThrows(TaskHold::class.java) { delivery.checkBuildPrerequisites(blocked) {} }
            delivery.copy(run = delivery.run!!.withFacts("version" to "saved")).checkBuildPrerequisites(blocked) {}
        }
        val test = state.withFacts("goal" to "source", "needsTests" to "true")
        assertThrows(TaskHold::class.java) { run.copy(run = test).checkBuildPrerequisites(blocked) {} }
        run.copy(run = test.withFacts("tests" to "verified")).checkBuildPrerequisites(blocked) {}
        record("编译测试", RunKind.TEST).checkBuildPrerequisites(blocked) {}
    }

    @Test fun sourceOnlyChangesRemainAvailableAndBuiltInProjectsNeverRequireTheWorker() {
        for (task in listOf("分析构建失败日志", "解释如何构建 APK", "只修改代码，不要编译或跑单元测试",
            "帮我写单元测试", "打开 build.gradle.kts", "修复编译错误", "只读检查现有 APK", "打包源码 ZIP",
            "Review the build script", "Add tests without running them", "do not build the app")) {
            val notes = mutableListOf<String>()
            record(task).checkBuildPrerequisites(ProjectBuildPreflight.unknown, notes::add)
            assertTrue("无法核实" in notes.single())
        }
        record("打包 APK").checkBuildPrerequisites(ProjectBuildPreflight.builtIn) {}
        record("打包 APK", RunKind.BUILD).checkBuildPrerequisites(ProjectBuildPreflight.builtIn) {}
        record("打包 APK").checkBuildPrerequisites(check(ok)) {}
    }
}
