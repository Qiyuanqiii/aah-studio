package dev.aah.lab

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class DirectDependencyPreflightTest {
    private val coordinate = "dev.aah.test:offline-missing:1.0.0"
    private val hash = "672d2a76e9870ecb15ca7d9ca4dc8998da935f2ea5f3c2d6aa948f2f271929cc"
    private val script = "dependencies {\n    implementation(\"$coordinate\")\n}"
    private val ready = checkGradleBuild(WorkerInstall.VERIFIED,
        { WorkerReadiness(1, "8.11.1", "present", "present") },
        { "distributionUrl=https\\://example.invalid/gradle-8.11.1-bin.zip" })

    private fun record(task: String) = StudioTaskRecord(StudioTaskScope(TaskMode.PROJECT, null, "", ""), task,
        run = StudioRun(RunKind.MODEL, "example", ApprovalMode.AUTO))

    @Test fun missingLiteralInSelectedModuleStopsBeforeReservation() {
        val item = record("仅运行 :core:test")
        val seen = mutableListOf<String>()
        val result = ready.checkDirectDependencies(item.dependencyTasks { error("explicit module") }, { error("explicit module") }, { path ->
            if (path == "core/build.gradle.kts") script else null
        }) { keys ->
            seen.addAll(keys)
            DirectCacheReport(1, "8.11.1", "present", keys)
        }
        assertEquals(listOf(hash), seen)
        assertEquals(listOf(coordinate), result.unindexed)
        assertTrue(result.showSetup)
        assertFalse(result.summary.contains(coordinate)) // Visible locally, not copied into task receipts.
        var reservations = 0
        val hold = assertThrows(TaskHold::class.java) {
            item.checkBuildPrerequisites(result) {}
            reservations++
        }
        assertTrue(hold.message.orEmpty().contains("离线缓存未找到"))
        assertEquals(0, reservations)
    }

    @Test fun assemblyDoesNotSelectTestsOrVariants() {
        val declarations = """
            dependencies {
                testImplementation '$coordinate'
                releaseImplementation 'org.example:release:1.0'
                debugImplementation 'org.example:debug:1.0'
            }
        """.trimIndent()
        fun check(task: String) = ready.checkDirectDependencies(listOf(task), { true },
            { path -> declarations.takeIf { path == "core/build.gradle" } }) {
            assertEquals(listOf(hash), it)
            DirectCacheReport(1, "8.11.1", "present", it)
        }
        assertSame(ready, check(":core:assembleDebug"))
        assertSame(ready, check(":app:test"))
        assertTrue(check(":core:test").blocked)
        assertTrue(check(":core:testDebugUnitTest").blocked)
    }

    @Test fun unqualifiedWrapperTasksUseTheirOwnTestScope() {
        fun check(task: String, app: Boolean): Boolean {
            val explicit = record("./gradlew $task").dependencyTasks { app }
            assertEquals(listOf(task), explicit)
            val files = mapOf((if (app) "app/build.gradle" else "build.gradle") to
                "dependencies {\n    testImplementation '$coordinate'\n}")
            return ready.checkDirectDependencies(explicit, { app }, files::get) { keys ->
                DirectCacheReport(1, "8.11.1", "present", keys)
            }.blocked
        }
        val description = "Update the README example for `./gradlew :app:assembleDebug`, then run :core:test"
        assertEquals(listOf(":core:test"), record(description).dependencyTasks { error("explicit module") })
        for (app in listOf(false, true)) {
            assertFalse(check("assembleDebug", app))
            assertFalse(check("assembleRelease", app))
            assertTrue(check("test", app))
        }
    }

    @Test fun sourceOnlyAndUnresolvedScriptsDoNotQueryTheIndex() {
        val source = record("只修改按钮文案，不运行测试")
        assertTrue(source.dependencyTasks { error("read") }.orEmpty().isEmpty())
        for (value in listOf("// $script", "/* $script */", "if (flag) {\n$script\n}", "val sample = \"\"\"\n$script\n\"\"\"",
            "dependencies {\n    if (flag)\n        implementation '$coordinate'\n}",
            "dependencies { implementation(\"dev.example:demo:1.+\") }", "resolutionStrategy.eachDependency { }\n$script",
            "dependencies { implementation(libs.demo) }", "dependencies { implementation(\"g:m:1.0-SNAPSHOT\") }")) {
            assertSame(ready, ready.checkDirectDependencies(null, { false }, { value }) { error("unexpected lookup") })
        }
        assertSame(ready, ready.checkDirectDependencies(source.dependencyTasks { error("read") }, { error("read") }, { error("read") }) {
            error("unexpected lookup")
        })
    }

    @Test fun hitsAndUnverifiableRepliesDoNotClaimMissingDependencies() {
        for (reply in listOf(null, DirectCacheReport(1, "8.11.1", "present", emptyList()),
            DirectCacheReport(2, "8.11.1", "present", listOf(hash)), DirectCacheReport(1, "8.10", "present", listOf(hash)),
            DirectCacheReport(1, "8.11.1", "present", listOf("unknown")), DirectCacheReport(1, "8.11.1", "unknown", null))) {
            var lookups = 0
            assertSame(ready, ready.checkDirectDependencies(null, { true }, { path ->
                script.takeIf { path == "app/build.gradle.kts" }
            }) { lookups++; reply })
            assertEquals(1, lookups)
        }
        assertThrows(CancellationException::class.java) {
            ready.checkDirectDependencies(null, { true }, { script }) { throw CancellationException() }
        }
        val denied = ProjectBuildPreflight.unknown
        assertSame(denied, denied.checkDirectDependencies(null, { error("read") }, { error("read") }) { error("query") })
    }

    @Test fun projectsWithVisibleResolutionOverridesDeferToGradle() {
        for ((path, overrides) in listOf(
            "settings.gradle" to "project(':core').projectDir = file('different')",
            "settings.gradle.kts" to "project(\":core\").buildFileName = \"custom.gradle.kts\"",
            "settings.gradle.kts" to "includeBuild(\"../substitute\")",
            "build.gradle" to "allprojects { configurations.all { resolutionStrategy.dependencySubstitution {} } }",
            "build.gradle.kts" to "allprojects { repositories { maven { url = uri(\"local\") } } }",
        )) {
            val files = mapOf(path to overrides, "core/build.gradle.kts" to script)
            assertSame(ready, ready.checkDirectDependencies(listOf(":core:test"), { false }, files::get) {
                error("do not infer cache misses when resolution may use local sources")
            })
        }
    }

    @Test fun boundedUniqueDigestsAndNoRawScript() {
        val body = (0..70).joinToString("\n") { "implementation 'a:item:1.0.$it'\nimplementation 'a:item:1.0.$it'" }
        var inspected = 0
        val result = ready.checkDirectDependencies(null, { false }, {
            if (it == "build.gradle") "dependencies {\n$body\n}" else null
        }) { keys ->
            inspected = keys.size
            assertEquals(64, keys.distinct().size)
            assertTrue(keys.all { it.matches(Regex("[0-9a-f]{64}")) })
            DirectCacheReport(1, "8.11.1", "present", emptyList())
        }
        assertSame(ready, result)
        assertEquals(64, inspected)
    }
}
