package dev.aah.lab

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OfflineComposeProjectTest {
    private val sample = File("../samples/compose-counter").canonicalFile

    @Test fun readsTheSameModuleBuiltByDesktopGradle() {
        val profile = OfflineComposeProject.read(sample)
        assertEquals("dev.aah.sample.counter", profile.applicationId)
        assertEquals(36, profile.targetSdk)
        assertEquals(1, profile.versionCode)
    }

    @Test fun leadingUtf8BomDoesNotPreventLoadingAnOfflineMultiModuleProject() {
        val fixture = File("../samples/modular-counter")
        val root = Files.createTempDirectory("aah-bom-project").toFile()
        try {
            for (path in listOf("settings.gradle.kts", "build.gradle.kts", "app/build.gradle.kts", "core/build.gradle.kts")) {
                val target = root.resolve(path)
                checkNotNull(target.parentFile).mkdirs()
                target.writeText("\uFEFF" + fixture.resolve(path).readText())
            }
            val expected = OfflineComposeProject.read(fixture)
            val actual = OfflineComposeProject.read(root)
            assertEquals(expected.applicationId, actual.applicationId)
            assertEquals(expected.requiredLibraries().keys, actual.requiredLibraries().keys)
            assertEquals(expected.preBuild, actual.preBuild)
            assertEquals("v\uFEFF1", BuildTokens("\"v\uFEFF1\"", "build.gradle.kts").literal())
        } finally { root.deleteRecursively() }
    }

    @Test fun discoversModulesWithoutAnExplicitRootProjectName() {
        val settings = sample.resolve("settings.gradle.kts").readLines()
            .filterNot { it.trimStart().startsWith("rootProject.name") }
            .joinToString("\n") + "\ninclude(\":shared-test\")"
        assertEquals(setOf("app", "shared-test"), readGradleSettings(settings).modules)
    }

    @Test fun reportsTheLocationOfAnUnsupportedPluginDeclaration() {
        val script = """
            /* project header
            */
            plugins {
                alias(libs.plugins.android.application) apply false
            }
        """.trimIndent()
        val error = assertThrows(IllegalArgumentException::class.java) {
            BuildTokens(script, "build.gradle.kts").match("plugins { id(")
        }
        assertEquals("build.gradle.kts:4 · 预期 id，读到 alias", error.message)
    }

    @Test fun readsModuleDependencyAndExecutesTheDeclaredCopyInTheBuildSnapshot() {
        val profile = OfflineComposeProject.read(File("../samples/modular-counter"))
        assertEquals("https://maven.aliyun.com/repository/central", profile.repositoryUrl)
        assertEquals(setOf("core"), profile.appDependencies.projects)
        assertEquals(setOf("commons-codec:commons-codec:1.18.0"), profile.libraries.getValue("core").maven)
        val module = Files.createTempDirectory("aah-copy").toFile()
        try {
            val source = module.resolve("src/main/templates/label.txt")
            checkNotNull(source.parentFile).mkdirs()
            source.writeText("verified input")
            assertEquals(1, profile.preBuild.single().execute(module))
            assertEquals("verified input", module.resolve("src/main/assets/label.txt").readText())
            assertThrows(IllegalArgumentException::class.java) {
                CopyInputs("escape", "src/main/templates", "src/main/../../other").execute(module)
            }
        } finally { module.deleteRecursively() }
    }

    @Test fun nestedCommentsAreTriviaInEveryOfflineProjectScript() {
        val fixture = File("../samples/modular-counter")
        val root = Files.createTempDirectory("aah-nested-comments").toFile()
        try {
            val comment = """/* note /* old /* example */ still old */ end */"""
            for (path in listOf("settings.gradle.kts", "build.gradle.kts", "app/build.gradle.kts", "core/build.gradle.kts")) {
                val target = root.resolve(path)
                checkNotNull(target.parentFile).mkdirs()
                val bom = if (path == "settings.gradle.kts") "\uFEFF" else ""
                target.writeText(bom + fixture.resolve(path).readText().replaceFirst("{", comment + "{"))
            }
            val app = root.resolve("app/build.gradle.kts")
            app.writeText(app.readText().replace("versionName = \"1.0\"", "versionName = \"/*1.0*/\" // /* not a block"))
            val actual = OfflineComposeProject.read(root)
            assertEquals("/*1.0*/", actual.versionName)
            val expected = OfflineComposeProject.read(fixture)
            assertEquals(expected.applicationId, actual.applicationId)
            assertEquals(expected.requiredLibraries().keys, actual.requiredLibraries().keys)
            assertEquals(expected.preBuild, actual.preBuild)

            val buildFile = root.resolve("build.gradle.kts")
            buildFile.writeText("/* outer\n /* nested */\n*/\n" + buildFile.readText().replaceFirst("id(", "alias("))
            val error = assertThrows(IllegalArgumentException::class.java) { OfflineComposeProject.read(root) }
            assertEquals("build.gradle.kts:5 · 预期 id，读到 alias", error.message)
        } finally { root.deleteRecursively() }
    }

    @Test fun unclosedOuterCommentIsNotSilentlyDiscarded() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            BuildTokens("plugins {}\n/* outer /* closed only the inner */", "build.gradle.kts")
                .apply { match("plugins {}"); end() }
        }
        assertEquals("build.gradle.kts:2 · 块注释未闭合", error.message)
    }

    @Test fun readsChangedGradleValuesAndRejectsUnsupportedDependencies() {
        val root = Files.createTempDirectory("aah-offline-profile-").toFile()
        try {
            for (path in listOf("settings.gradle.kts", "build.gradle.kts", "app/build.gradle.kts")) {
                sample.resolve(path).copyTo(root.resolve(path))
            }
            val module = root.resolve("app/build.gradle.kts")
            module.writeText(module.readText().replace("dev.aah.sample.counter", "test.example.app")
                .replace("versionCode = 1", "versionCode = 7"))
            assertEquals("test.example.app", OfflineComposeProject.read(root).applicationId)
            assertEquals(7, OfflineComposeProject.read(root).versionCode)
            module.appendText("\ndependencies { implementation(\"example:unavailable:1.+\") }")
            assertThrows(IllegalArgumentException::class.java) { OfflineComposeProject.read(root) }
        } finally { root.deleteRecursively() }
    }
}
