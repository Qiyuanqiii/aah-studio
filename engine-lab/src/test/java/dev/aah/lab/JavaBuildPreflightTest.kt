package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class JavaBuildPreflightTest {
    private val testOnly = "dev.aah.test:offline-missing:1.0.0"
    private val always = "dev.aah.test:main:2.0"
    private val ready = checkGradleBuild(WorkerInstall.VERIFIED,
        { WorkerReadiness(1, "9.3.1", "present", "present") },
        { "distributionUrl=https://example.invalid/gradle-9.3.1-bin.zip" })
    private fun record(task: String) = StudioTaskRecord(StudioTaskScope(TaskMode.PROJECT, null, "", ""),
        "运行 ./gradlew $task", run = StudioRun(RunKind.MODEL, "local", ApprovalMode.AUTO))

    private fun preflight(task: String = ":core:build", header: String = "plugins { id 'java' }",
        production: String = "", cached: Boolean = false, state: String = "present", scriptPath: String = "core/build.gradle",
    ): ProjectBuildPreflight {
        val module = "$header\nrepositories { mavenCentral() }\ndependencies {\n" +
            "    testImplementation(\"$testOnly\")\n$production\n}"
        val files = mapOf(scriptPath to module)
        val app = scriptPath.startsWith("app/")
        return ready.checkDirectDependencies(record(task).dependencyTasks { app }, { app }, files::get) { hashes ->
            DirectCacheReport(1, "9.3.1", state, if (cached) emptyList() else hashes)
        }
    }

    @Test fun javaBuildShowsAnActionableTestCacheHintWithoutHoldingTheRun() {
        for ((header, path) in listOf(
            "plugins { id 'java' }" to "core/build.gradle",
            "// Java module\nplugins {\n    id(\"java-library\")\n}" to "core/build.gradle.kts",
            "plugins { java }" to "core/build.gradle.kts",
            "plugins { `java-library` }" to "core/build.gradle.kts",
        )) {
            val result = preflight(header = header, scriptPath = path)
            assertEquals(header, listOf(testOnly), result.unindexed)
            assertFalse(result.blocked)
            assertTrue(result.showSetup)
            val notes = mutableListOf<String>()
            record(":core:build").checkBuildPrerequisites(result, notes::add)
            assertTrue(notes.single().contains("测试依赖"))
            assertFalse(notes.single().contains(testOnly))
            result.requireBuild() // No sources or a different graph can legitimately skip test classpaths.
        }
    }

    @Test fun testCacheHintDoesNotChangeAssemblyCustomOrExcludedTasks() {
        for (task in listOf(":core:assemble", ":core:build -x test", ":core:build -x :core:test",
            ":core:build --exclude-task=:core:test", "build --exclude-task test")) {
            assertSame(task, ready, preflight(task))
        }
        for (header in listOf("plugins { id 'base' }", "// plugins { java }", "plugins { id 'java' apply false }",
            "plugins { id 'example.custom' }\n// plugins { java }")) {
            assertSame(header, ready, preflight(header = header))
        }
        assertSame(ready, preflight(cached = true))
        for (state in listOf("missing", "invalid")) {
            assertSame(ready, preflight(state = state))
            assertTrue(preflight(production = "    implementation '$always'", state = state).blocked)
        }
    }

    @Test fun excludingTestsDoesNotSilenceRequiredProductionDependencies() {
        for (exclude in listOf("-x test", "-x :core:test", "--exclude-task=:core:test", "--exclude-task test", "-xtest")) {
            val result = preflight(":core:build $exclude", production = "    implementation '$always'")
            assertTrue(exclude, result.blocked)
            assertEquals(exclude, listOf(always), result.unindexed)
        }
        assertEquals(listOf(always), preflight(":core:build :core:test -x :core:test",
            production = "    implementation '$always'").unindexed)
        for (ending in listOf("。", "，再继续", ", then continue", ".", "！")) {
            assertSame(ending, ready, preflight(":core:build -x :core:test$ending"))
            assertEquals(ending, listOf(always), preflight(":core:build -x :core:test$ending",
                production = "    implementation '$always'").unindexed)
        }
        assertTrue(preflight(":core:test -x :core:test.quick").blocked)
        assertTrue(preflight(":core:test -x :other:test").blocked)
        assertSame(ready, preflight(":core:build -x :core:build", production = "    implementation '$always'"))
    }

    @Test fun anExplicitTestOrRequiredProductionDependencyStillHolds() {
        assertTrue(preflight(":core:test").blocked)
        assertTrue(preflight(":core:build :core:test").blocked)
        val production = preflight(production = "    implementation '$always'")
        assertTrue(production.blocked)
        assertEquals(listOf(always), production.unindexed)
        assertThrows(TaskHold::class.java) { record(":core:build").checkBuildPrerequisites(production) {} }
        // The same coordinate in both roles is required, not advisory.
        val shared = preflight(production = "    implementation '$testOnly'")
        assertTrue(shared.blocked)
        assertEquals(listOf(testOnly), shared.unindexed)
    }

    @Test fun unqualifiedTaskExclusionsMatchTheResolvedModule() {
        for (exclude in listOf("-x :app:test", "--exclude-task=app:test", "-xapp:test")) {
            assertSame(exclude, ready, preflight("test $exclude", scriptPath = "app/build.gradle"))
            assertTrue(exclude, preflight("test $exclude", scriptPath = "build.gradle").blocked)
        }
        assertTrue(preflight("test -x :test", scriptPath = "app/build.gradle").blocked)
        assertSame(ready, preflight("test -x :test", scriptPath = "build.gradle"))
        assertTrue(preflight("test -x :other:test", scriptPath = "app/build.gradle").blocked)
        val unreadable = record("test -x :app:test").dependencyTasks { throw java.io.IOException("unavailable") }
        assertEquals(emptyList<String>(), unreadable)
    }

    @Test fun eachCommandHasItsOwnExclusionsAndBuildHint() {
        for (separator in listOf(" && ", "; ", "\n", "，然后运行 ", " then run ")) {
            assertTrue(preflight(":core:test -x test" + separator + "./gradlew :core:test").blocked)
            assertTrue(preflight("test -x :app:test" + separator + "./gradlew test", scriptPath = "app/build.gradle").blocked)
            assertTrue(preflight(":core:test" + separator + "./gradlew :core:build -x test").blocked)
            val hint = preflight(":core:build -x test" + separator + "./gradlew :core:build")
            assertFalse(hint.blocked)
            assertEquals(listOf(testOnly), hint.unindexed)
        }
        assertSame(ready, preflight(":core:test -x test && ./gradlew :core:assemble"))
        assertTrue(preflight(":core:test -x test\n运行 :core:test").blocked)
        assertTrue(preflight(":then:test", scriptPath = "then/build.gradle").blocked)
    }
}
