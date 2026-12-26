package dev.aah.lab

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OfflineTestSourceDependenciesTest {
    @Test fun onlyCompilableTestSourcesRequireJUnitInTheDescriptor() {
        val root = Files.createTempDirectory("offline-source-sets").toFile()
        try {
            val project = File("../samples/modular-counter")
            for (path in listOf("settings.gradle.kts", "build.gradle.kts", "app/build.gradle.kts", "core/build.gradle.kts")) {
                project.resolve(path).copyTo(root.resolve(path))
            }
            val build = root.resolve("app/build.gradle.kts")
            val withJUnit = build.readText()
            val withoutJUnit = withJUnit.lineSequence().filterNot { "junit:junit" in it }.joinToString("\n")
            fun input(path: String) = root.resolve("app/src/test/$path").apply {
                checkNotNull(parentFile).mkdirs()
                writeText("fixture")
            }
            build.writeText(withoutJUnit)
            for (ignored in listOf("resources/example.java", "resources/data.json", "java/README.md", "kotlin/data.txt",
                    "kotlin/example/NotCompiled.java")) input(ignored)
            val expected = OfflineComposeProject.read(root).applicationId
            for (source in listOf("java/example/CounterTest.java", "java/example/MixedTest.kt", "kotlin/example/CounterTest.kt")) {
                val file = input(source)
                val missing = assertThrows(IllegalArgumentException::class.java) { OfflineComposeProject.read(root) }
                assertEquals("测试需要声明 junit:junit:4.13.2", missing.message)
                build.writeText(withJUnit)
                assertEquals(expected, OfflineComposeProject.read(root).applicationId)
                check(file.delete())
                build.writeText(withoutJUnit)
            }
        } finally { root.deleteRecursively() }
    }
}
