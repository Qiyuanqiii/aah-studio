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
}
