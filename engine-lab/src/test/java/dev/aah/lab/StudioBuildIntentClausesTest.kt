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
            "-Pnote=\"do not use; then :legacy:test\"", "--project-dir \"scripts/no space/..\"")) {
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
}
