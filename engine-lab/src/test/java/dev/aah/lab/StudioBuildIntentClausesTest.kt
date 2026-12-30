package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioBuildIntentClausesTest {
    private fun task(text: String) = StudioTaskRecord(StudioTaskScope(TaskMode.PROJECT, null, "", ""), text,
        run = StudioRun(RunKind.MODEL, "demo", ApprovalMode.AUTO))

    private fun absentWorker() = checkGradleBuild(WorkerInstall.MISSING,
        { error("absent worker must not be queried") }, { error("absent worker must not read the wrapper") })

    @Test fun aNamedFileEditRestrictionCannotHideAConfirmedMissingWorker() {
        val missing = absentWorker()
        for (text in listOf("Do not edit build.gradle.kts. Run :app:test.",
            "Run :app:test. Do not edit build.gradle.kts.", "Do not edit README. Run :leg:test.",
            "Don't modify the README.md.\r\nRun ./gradlew :app:test",
            "Do not change app/build.gradle\nRun :app:test", "Do not edit settings.gradle. Run the tests.",
            "Build the app. Do not edit README.", "Do not edit README. Run :no-op:test.")) {
            val hold = assertThrows(text, TaskHold::class.java) { task(text).checkBuildPrerequisites(missing) {} }
            assertEquals(text, RunPhase.REVIEW, hold.phase)
        }
    }

    @Test fun theNewWorkerDecisionCannotSelectAnAbbreviatedProjectOrTheDefaultCache() {
        val ready = checkGradleBuild(WorkerInstall.VERIFIED, { WorkerReadiness(1, "9.3.1", "present", "present") },
            { "distributionUrl=https://example.invalid/gradle-9.3.1-bin.zip" })
        // In a build with :application and :legacy, :app and :leg need not refer to app/ or leg/.
        val unrelated = mapOf("app/build.gradle" to "dependencies { testImplementation 'dev.example:orphan-app:1.0' }",
            "leg/build.gradle" to "dependencies { testImplementation 'dev.example:orphan-leg:1.0' }")
        val cases = mapOf(
            "Do not edit build.gradle.kts. Run :app:test." to emptyList(),
            "Do not edit README. Run :leg:test." to emptyList(),
            "Do not edit README. Run the tests." to emptyList(),
            "Build the app. Do not edit README." to emptyList(),
            "Do not run :legacy:build; run :app:test" to listOf(":legacy:build", ":app:test"),
            "Do not run :api:build; run :leg:test" to listOf(":api:build", ":leg:test"),
        )
        for ((text, expected) in cases) {
            val record = task(text)
            var appChecks = 0
            var probes = 0
            val reads = mutableListOf<String>()
            val selected = record.dependencyTasks { appChecks++; true }
            assertEquals(text, expected, selected)
            val result = ready.checkDirectDependencies(selected, { appChecks++; true }, { path ->
                reads += path
                unrelated[path]
            }) { hashes -> probes++; DirectCacheReport(1, "9.3.1", "present", hashes) }
            assertEquals(text, 0, appChecks)
            assertEquals(text, emptyList<String>(), reads)
            assertEquals(text, 0, probes)
            assertSame(text, ready, result)
            record.checkBuildPrerequisites(result) {}
        }
    }

    @Test fun onlyAnAbsentPackageGetsTheAdditionalHold() {
        val record = task("Do not edit README. Run :app:test.")
        val ready = WorkerReadiness(1, "9.3.1", "present", "present")
        fun checked(state: WorkerReadiness, wrapper: String? = "distributionUrl=file:/gradle-9.3.1-bin.zip") =
            checkGradleBuild(WorkerInstall.VERIFIED, { state }, { wrapper })
        for (result in listOf(ProjectBuildPreflight.builtIn, ProjectBuildPreflight.unknown,
            checkGradleBuild(WorkerInstall.SIGNATURE_MISMATCH, { null }, { null }),
            checked(ready), checked(ready, null), checked(ready.copy(gradleVersion = "8.11.1")),
            checked(ready.copy(toolchain = "missing")), checked(ready.copy(dependencies = "missing")),
            checked(ready.copy(dependencies = "invalid")))) {
            record.checkBuildPrerequisites(result) {}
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
            assertThrows(text, TaskHold::class.java) { record.checkBuildPrerequisites(absentWorker()) {} }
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
            record.checkBuildPrerequisites(absentWorker()) {}
        }
    }

    @Test fun uncertainOrConflictingRestrictionsAreNotPositiveOverrides() {
        for (text in listOf("Do not run anything. Run :app:test.", "Do not run :app:test. Run :app:test.",
            "Do not run :app:build. Run :app:test.", "Do not edit README. Run :app:test in the docs.")) {
            val record = task(text)
            assertFalse(text, record.needsProjectBuild())
            record.checkBuildPrerequisites(absentWorker()) {}
        }
        val record = task("Do not edit build.gradle.kts. Run :app:test.")
        val source = record.copy(run = record.run!!.withFacts("goal" to "source"))
        assertFalse(source.needsProjectBuild())
        source.checkBuildPrerequisites(absentWorker()) {}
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

    @Test fun abbreviationsAndPotentiallyOverlappingModuleTasksUseTheOriginalParser() {
        for (text in listOf("Do not run :leg:test. Run :legacy:test.", // :leg may select :legacy
            "Do not run :mAL:test. Run :my-awesome-library:test.",
            "Do not run :leg:te. Run :legacy:test.",
            "Do not run :leg:build. Run :legacy:test.",
            "Do not run :legacy:test. Run :app:build.")) {
            val record = task(text)
            assertFalse(text, record.needsProjectBuild())
            assertEquals(text, emptyList<String>(), record.dependencyTasks { error("no lookup") })
            record.checkBuildPrerequisites(absentWorker()) {}
        }
        // Fallback is not a blanket veto: the original parser regards the semicolon as a new clause.
        val record = task("Do not run :leg:test; Run :legacy:test.")
        assertEquals(listOf(":leg:test", ":legacy:test"), record.dependencyTasks { error("explicit targets") })
        assertThrows(TaskHold::class.java) { record.checkBuildPrerequisites(absentWorker()) {} }
    }

    @Test fun savedFactsAndManualRunKindsTakePriorityOverTheFilePair() {
        val record = task("Do not edit build.gradle.kts. Run :app:test.")
        val run = record.run!!
        val missing = absentWorker()
        for (state in listOf(null, run.copy(kind = RunKind.TEST), run.withFacts("goal" to "source"),
            run.withFacts("goal" to "files"), run.withFacts("version" to "1"),
            run.withFacts("goal" to "source", "needsTests" to "true", "tests" to "verified"))) {
            record.copy(run = state).checkBuildPrerequisites(missing) {}
        }
        for (state in listOf(run.copy(kind = RunKind.BUILD), run.withFacts("goal" to "apk"),
            run.withFacts("goal" to "source", "version" to "1", "needsTests" to "true"))) {
            assertThrows(TaskHold::class.java) { record.copy(run = state).checkBuildPrerequisites(missing) {} }
        }
    }
}
