package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioBuildIntentClausesTest {
    private fun task(text: String) = StudioTaskRecord(StudioTaskScope(TaskMode.PROJECT, null, "", ""), text,
        run = StudioRun(RunKind.MODEL, "demo", ApprovalMode.AUTO))

    @Test fun independentSentencesRetainTheBuildActionInEitherOrder() {
        for (text in listOf("Do not edit build.gradle.kts. Run :app:test.",
            "Run :app:test. Do not edit build.gradle.kts.")) {
            val record = task(text)
            var reservations = 0
            assertTrue(text, record.needsProjectBuild())
            assertEquals(listOf(":app:test"), record.dependencyTasks { true })
            assertThrows(TaskHold::class.java) {
                record.checkBuildPrerequisites(ProjectBuildPreflight.unknown) {}
                reservations++
            }
            assertEquals(0, reservations)
        }
    }

    @Test fun aNegativeOrDocumentedModuleDoesNotBlockAnUnrelatedRequestedTest() {
        for (text in listOf("Do not run ./gradlew :legacy:build; run ./gradlew :app:test",
            "Explain :legacy:build, then run :app:test",
            "不要执行 :legacy:build。运行 :app:test")) {
            assertEquals(text, listOf(":app:test"), task(text).dependencyTasks { error("explicit module") })
        }
    }

    @Test fun mentionedModuleDoesNotHideAnActualOfflineCacheMissInTheRequestedModule() {
        val record = task("Do not run ./gradlew :legacy:build; run ./gradlew :app:test")
        val ready = checkGradleBuild(WorkerInstall.VERIFIED,
            { WorkerReadiness(1, "8.11.1", "present", "present") },
            { "distributionUrl=https://example.invalid/gradle-8.11.1-bin.zip" })
        val coordinate = "dev.example:uncached-test:1.0"
        val files = mapOf("app/build.gradle" to "dependencies {\n    testImplementation '$coordinate'\n}")
        val result = ready.checkDirectDependencies(record.dependencyTasks { true }, { true }, files::get) { hashes ->
            DirectCacheReport(1, "8.11.1", "present", hashes)
        }
        assertEquals(listOf(coordinate), result.unindexed)
        assertThrows(TaskHold::class.java) { record.checkBuildPrerequisites(result) {} }
    }

    @Test fun aDotInsideOneExplanationIsNotANewCommand() {
        for (text in listOf("Explain e.g. run the tests.", "Do not run ./gradlew.bat :app:test.",
            "Explain why README.md says to build the app.")) {
            assertFalse(text, task(text).needsProjectBuild())
            assertEquals(emptyList<String>(), task(text).dependencyTasks { true })
        }
    }

    @Test fun quotedExamplesCannotHoldAnExplanationAtTheBuildGate() {
        for (text in listOf(
            "Explain the README line “Install the SDK. Run the tests.”",
            "Explain what the label ‘Step 1. Run ./gradlew :app:test’ means.",
            "Explain: ‘Don’t panic. Run ./gradlew :app:test’.",
            "Explain \"Step 1; then run ./gradlew :app:test\".",
            "Explain 'Step 1. Run ./gradlew :app:test'.",
            "Explain `Step 1. Run ./gradlew :app:test`.",
            "Explain \"Set \\\"debug\\\". Run the tests.\"",
            "解释「步骤一。\n运行 :app:test」的含义。",
            "Explain this example:\n```text\nInstall the SDK.\nRun ./gradlew :app:test\n```",
        )) {
            val record = task(text)
            assertFalse(text, record.needsProjectBuild())
            assertEquals(text, emptyList<String>(), record.dependencyTasks { error("no project lookup") })
            record.checkBuildPrerequisites(ProjectBuildPreflight.unknown) {} // No TaskHold.
        }
    }

    @Test fun anInstructionOutsideTheQuotationStillSelectsItsOwnTarget() {
        for (text in listOf(
            "Explain the label “Step 1. Run :legacy:test”. Run `:lib:test`.",
            "Explain the README line “Install the SDK. Run :legacy:test.” Run :lib:test.",
            "Explain `Step 1. Run :legacy:test`, then run `./gradlew :lib:test`.",
            "Explain what 'Run :legacy:test' means. Run './wrapper folder/gradlew' \":lib:test\" --no-daemon.",
            "Don't edit build.gradle.kts. Run :lib:test.",
            "解释「步骤一。运行 :legacy:test」。运行 :lib:test",
        )) {
            val record = task(text)
            assertTrue(text, record.needsProjectBuild())
            assertEquals(text, listOf(":lib:test"), record.dependencyTasks { error("explicit module") })
        }
    }

    @Test fun projectDirectoryArgumentsDoNotEndANegatedCommand() {
        for (option in listOf("-p .", "--project-dir ..", "--project-dir=.", "-p ../.", "-p 'release. One'")) {
            val negative = "Do not run ./gradlew $option :app:test"
            val record = task(negative)
            assertFalse(negative, record.needsProjectBuild())
            assertEquals(emptyList<String>(), record.dependencyTasks { error("no project lookup") })
            assertEquals(listOf(":lib:test"), task("$negative. Run :lib:test.").dependencyTasks { error("explicit module") })
        }
    }

    @Test fun commandOptionsAndPathsAreNotProseNegations() {
        for (suffix in listOf("--no-daemon", "--no-build-cache --info", "-Pnote=skip", "-Pfile=../no/project",
            "-Pnote=\"do not use; then :legacy:test\"")) {
            val command = "./gradlew :lib:test $suffix"
            for (text in listOf(command, "Run tests.\n$command", "Run `$command`")) {
                val record = task(text)
                assertTrue(text, record.needsProjectBuild())
                assertEquals(text, listOf(":lib:test"), record.dependencyTasks { error("explicit module") })
            }
            assertFalse(task("Do not run $command").needsProjectBuild())
        }
    }

    @Test fun singleQuotesNextToChineseTextAreNotEnglishApostrophes() {
        for ((open, close) in listOf("'" to "'", "‘" to "’")) {
            val label = "解释${open}Step 1. Run ./gradlew :legacy:test${close}的含义"
            assertFalse(label, task(label).needsProjectBuild())
            assertEquals(emptyList<String>(), task(label).dependencyTasks { error("no lookup") })
            assertEquals(listOf(":lib:test"), task("$label。运行 :lib:test").dependencyTasks { error("explicit module") })
        }
    }

    @Test fun anExplicitCurrentDirectoryDoesNotHideTheRequestedTask() {
        for (directory in listOf("-p .", "--project-dir=.", "--project-dir './'")) {
            val command = "run ./gradlew $directory :app:test"
            assertTrue(command, task(command).needsProjectBuild())
            assertEquals(listOf(":app:test"), task(command).dependencyTasks { error("explicit module") })
            assertFalse(command, task("Do not $command").needsProjectBuild())
        }
    }

    @Test fun separatelyQuotedDocumentationTokensNeverBecomeAnInvocation() {
        for (text in listOf(
            "Update the docs with this example: \"./gradlew\" \":app:test\".",
            "In the README, document the Windows command \"gradlew.bat\" \":app:test\".",
            "Add the following example, \"./gradlew\" \":app:test\".",
            "\"./gradlew\" \":app:test\" are the two tokens to add to the README.",
            "Add the two tokens './gradlew' ':app:test' to the guide.",
        )) {
            val record = task(text)
            assertFalse(text, record.needsProjectBuild())
            assertEquals(text, emptyList<String>(), record.dependencyTasks { error("no lookup") })
            record.checkBuildPrerequisites(ProjectBuildPreflight.unknown) {}
            val next = task("$text Run './wrapper folder/gradlew' \":lib:test\".")
            assertTrue(next.needsProjectBuild())
            assertEquals(text, listOf(":lib:test"), next.dependencyTasks { error("explicit module") })
        }
        for (text in listOf("Please run './wrapper folder/gradlew' \":lib:test\"",
            "Could you run './gradlew' ':lib:test'?", "Run tests.\n'./gradlew' ':lib:test' --no-daemon", "请帮我执行 './gradlew' ':lib:test'")) {
            assertEquals(text, listOf(":lib:test"), task(text).dependencyTasks { error("explicit module") })
        }
        val joined = task("Fix the warning and run './wrapper folder/gradlew' ':lib:test'.")
        assertEquals(listOf(":lib:test"), joined.dependencyTasks { error("explicit module") })
        val mixed = task("Run ./gradlew :lib:test and add the example \"./gradlew\" \":legacy:test\" to the README.")
        assertEquals(listOf(":lib:test"), mixed.dependencyTasks { error("explicit module") })
    }

    @Test fun unmatchedMeasurementsDoNotSwallowTheNextInstruction() {
        for (text in listOf(
            "Do not change the 6\" display layout.\nRun :app:test.",
            "Do not edit the 7\" tablet layout; run :app:test",
            "Don't change the 6\" label \"Run :legacy:build.\". Run :app:test.",
            "Do not edit the unfinished label “preview; run :app:test.",
        )) {
            val record = task(text)
            assertTrue(text, record.needsProjectBuild())
            assertEquals(text, listOf(":app:test"), record.dependencyTasks { error("explicit module") })
            assertThrows(TaskHold::class.java) { record.checkBuildPrerequisites(ProjectBuildPreflight.unknown) {} }
        }
    }

    @Test fun punctuationCanIntroduceAFollowUpButCommandTokensCannot() {
        for (text in listOf(
            "Don't edit the README—but run :app:test.",
            "Don't edit the README (but run :app:test).",
            "Do not build the app—but run :app:test.",
            "Do not build the app (then run :app:test).",
            "Do not build the app; then run :app:test.",
            "Don't edit docs/README—but run :app:test.",
        )) {
            val record = task(text)
            assertTrue(text, record.needsProjectBuild())
            assertEquals(text, listOf(":app:test"), record.dependencyTasks { error("explicit module") })
            assertThrows(TaskHold::class.java) { record.checkBuildPrerequisites(ProjectBuildPreflight.unknown) {} }
        }
        for (token in listOf("./tools/then/gradlew", ":but:build", "--then", "-Dlabel=but", "before.then.after",
            "-Pnote=demo—then", "./bin/gradlew—then", "-Pnote=(but", "./tools/(then)/gradlew")) {
            val record = task("Do not run $token :app:test.")
            assertFalse(token, record.needsProjectBuild())
            assertEquals(emptyList<String>(), record.dependencyTasks { error("no lookup") })
        }
    }

    @Test fun explicitProjectDirectoriesNeverReadAnUnrelatedCurrentModule() {
        val ready = checkGradleBuild(WorkerInstall.VERIFIED,
            { WorkerReadiness(1, "8.11.1", "present", "present") },
            { "distributionUrl=https://example.invalid/gradle-8.11.1-bin.zip" })
        val roots = mapOf("app/build.gradle" to "dependencies { testImplementation 'dev.example:outer-only:1.0' }",
            "nested/app/build.gradle" to "dependencies {}")
        for (options in listOf("--project-dir nested --no-daemon", "-p nested", "--project-dir=..",
            "--project-dir \"scripts/no space/..\"", "-p './nested'", "-p ../.", "-pnested",
            "\"--project-dir=nested\" --no-daemon", "\"-p\" nested")) {
            val cmd = "./gradlew :app:test $options"
            for (text in listOf("Run $cmd", "Run tests.\n$cmd", "Run `$cmd`")) {
                val record = task(text)
                assertTrue(text, record.needsProjectBuild()) // Still needs a Gradle worker.
                assertThrows(TaskHold::class.java) { record.checkBuildPrerequisites(ProjectBuildPreflight.unknown) {} }
                val reads = mutableListOf<String>()
                val selected = record.dependencyTasks { error("explicit module") }
                val checked = ready.checkDirectDependencies(selected, { error("no default") }, { path ->
                    reads += path
                    roots[path]
                }) { DirectCacheReport(1, "8.11.1", "present", it) }
                assertEquals(text, emptyList<String>(), selected)
                assertEquals(text, emptyList<String>(), reads)
                assertSame(text, ready, checked)
                record.checkBuildPrerequisites(checked) {}
            }
            for (sequence in listOf("Do not run $cmd; run :lib:test.", "$cmd && ./gradlew :lib:test")) {
                assertEquals(sequence, listOf(":lib:test"), task(sequence).dependencyTasks { true })
            }
        }
        val here = task("Run ./gradlew -p . :app:test --no-daemon")
        val checked = ready.checkDirectDependencies(here.dependencyTasks { true }, { true }, roots::get) {
            DirectCacheReport(1, "8.11.1", "present", it)
        }
        assertEquals(listOf("dev.example:outer-only:1.0"), checked.unindexed)
        assertThrows(TaskHold::class.java) { here.checkBuildPrerequisites(checked) {} }
    }
}
