package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioBuildIntentClausesTest {
    private fun task(text: String) = StudioTaskRecord(StudioTaskScope(TaskMode.PROJECT, null, "", ""), text,
        run = StudioRun(RunKind.MODEL, "demo", ApprovalMode.AUTO))

    @Test fun aFileEditRestrictionDoesNotCancelASeparateBuildRequest() {
        for (text in listOf("Do not edit build.gradle.kts. Run :app:test.",
            "Run :app:test. Do not edit build.gradle.kts.",
            "Don't modify the README.md.\r\nRun ./gradlew :app:test",
            "Do not change app/build.gradle\nRun :app:test")) {
            val record = task(text)
            assertEquals(text, listOf(":app:test"), record.dependencyTasks { error("explicit module") })
            assertThrows(text, TaskHold::class.java) { record.checkBuildPrerequisites(ProjectBuildPreflight.unknown) {} }
        }
        for (text in listOf("Do not edit settings.gradle. Run the tests.", "Build the app. Do not edit README.")) {
            assertTrue(text, task(text).needsProjectBuild())
            assertNull(text, task(text).dependencyTasks { true }) // Keep the existing default selection.
        }
    }

    @Test fun aSeparateNegatedModuleDoesNotHideTheRequestedModulesMissingDependency() {
        val ready = checkGradleBuild(WorkerInstall.VERIFIED,
            { WorkerReadiness(1, "8.11.1", "present", "present") },
            { "distributionUrl=https://example.invalid/gradle-8.11.1-bin.zip" })
        val coordinate = "dev.example:uncached-test:1.0"
        for (text in listOf("Do not run ./gradlew :legacy:build; run ./gradlew :app:test",
            "Run :app:test.\nDo not run :legacy:build.")) {
            val record = task(text)
            val selected = record.dependencyTasks { error("explicit module") }
            assertEquals(text, listOf(":app:test"), selected)
            val reads = mutableListOf<String>()
            val result = ready.checkDirectDependencies(selected, { true }, { path ->
                reads += path
                if (path == "app/build.gradle") "dependencies {\n    testImplementation '$coordinate'\n}" else null
            }) { DirectCacheReport(1, "8.11.1", "present", it) }
            assertTrue("app/build.gradle" in reads)
            assertFalse("legacy/build.gradle" in reads)
            assertEquals(text, listOf(coordinate), result.unindexed)
            assertThrows(text, TaskHold::class.java) { record.checkBuildPrerequisites(result) {} }
        }
    }

    @Test fun existingPositiveRequestsRetainTheirOriginalModule() {
        val cases = mapOf(
            "Run tests; ./gradlew :lib:test without editing files." to ":lib:test",
            "Run tests; ./gradlew :lib:test --exclude-task skip" to ":lib:test",
            "Do not edit the README—but do run :app:test." to ":app:test",
            "Do not edit the README—but also run :app:test." to ":app:test",
            "Do not edit the README—but first run :app:test." to ":app:test",
            "Do not edit the README (but do run :app:test)." to ":app:test",
            "Run ./gradlew :app:test and add \"--project-dir\" to list of options" to ":app:test",
        )
        for ((text, target) in cases) {
            val record = task(text)
            assertEquals(text, listOf(target), record.dependencyTasks { error("explicit module") })
            assertThrows(text, TaskHold::class.java) { record.checkBuildPrerequisites(ProjectBuildPreflight.unknown) {} }
        }
    }

    @Test fun documentationAndValuesDoNotCreateANewBuild() {
        for (text in listOf("Do not run ./gradlew -Pdomain=example.com. :app:test",
            "Explain Fig. 2 of the README which tells readers to run :app:test.",
            "Explain what the label ‘Step 1. Run ./gradlew :app:test’ means.",
            "Add the example `./gradlew :app:test --no-daemon` to README",
            "Do not run anything. Add `./gradlew` `:app:test` to README",
            "Do not edit the README example. Run :app:test.",
            "Do not edit build.gradle.kts. Run :app:test only as an example.")) {
            val record = task(text)
            assertFalse(text, record.needsProjectBuild())
            assertEquals(text, emptyList<String>(), record.dependencyTasks { error("no lookup") })
            record.checkBuildPrerequisites(ProjectBuildPreflight.unknown) {}
        }
    }

    @Test fun uncertainOrConflictingRestrictionsAreNotPositiveOverrides() {
        for (text in listOf("Do not run anything. Run :app:test.", "Do not run :app:test. Run :app:test.",
            "Do not run :app:build. Run :app:test.", "Do not edit README. Run :app:test in the docs.")) {
            val record = task(text)
            assertFalse(text, record.needsProjectBuild())
            record.checkBuildPrerequisites(ProjectBuildPreflight.unknown) {}
        }
        val record = task("Do not edit build.gradle.kts. Run :app:test.")
        val source = record.copy(run = record.run!!.withFacts("goal" to "source"))
        assertFalse(source.needsProjectBuild())
        source.checkBuildPrerequisites(ProjectBuildPreflight.unknown) {}
    }

    @Test fun punctuationInAnOptionDoesNotCauseANewOuterProjectCheck() {
        val record = task("Run ./gradlew :app:test --no-daemon -Planguages=en,fr --project-dir nested")
        val ready = checkGradleBuild(WorkerInstall.VERIFIED,
            { WorkerReadiness(1, "8.11.1", "present", "present") },
            { "distributionUrl=https://example.invalid/gradle-8.11.1-bin.zip" })
        val scripts = mapOf("app/build.gradle" to "dependencies { testImplementation 'dev.example:outer-only:1.0' }",
            "nested/app/build.gradle" to "dependencies {}")
        val reads = mutableListOf<String>()
        var probes = 0
        val result = ready.checkDirectDependencies(record.dependencyTasks { true }, { true },
            { path -> reads += path; scripts[path] }, { hashes ->
                probes++
                DirectCacheReport(1, "8.11.1", "present", hashes)
            })
        assertEquals(emptyList<String>(), reads)
        assertEquals(0, probes)
        assertSame(ready, result)
        record.checkBuildPrerequisites(result) {}
    }
}
