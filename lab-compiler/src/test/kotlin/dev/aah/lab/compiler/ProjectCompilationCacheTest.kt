package dev.aah.lab.compiler

import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectCompilationCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val directory get() = temporary.root.resolve("cache")
    private val events = mutableListOf<Pair<String, Boolean>>()
    private val observer: (String, Boolean) -> Unit = { stage, hit -> events.add(stage to hit) }
    private val cache by lazy { ProjectCompilationCache(directory, observer) }
    private val key = "1".repeat(64)
    private val second = "2".repeat(64)
    private val third = "3".repeat(64)
    private val entry get() = directory.resolve("main-$key.bin")

    private fun output() = temporary.newFolder().resolve("compiled")

    private fun build(cache: ProjectCompilationCache = this.cache, id: String? = key, stage: String = "main"): File {
        val target = output()
        cache.materialize(stage, id, target) {
            assertTrue(target.listFiles()!!.isEmpty())
            target.resolve("classes.dex").writeText(id.orEmpty())
            true
        }
        assertEquals(id.orEmpty(), target.resolve("classes.dex").readText())
        return target
    }

    @Test fun fullStageRestoredIntoPrivateWorkIncludingEmptyModulesAndMultidex() {
        val files = mapOf(
            "main-classes/kotlin/dev/中文.class" to byteArrayOf(0, 1, 2),
            "main-classes/kotlin/META-INF/main.kotlin_module" to byteArrayOf(1, 2),
            "resources/dev/R.class" to byteArrayOf(42),
            "java-library-0/dev/Lib.class" to byteArrayOf(7),
            "app-dex/classes.dex" to ByteArray(200_000) { it.toByte() },
            "app-dex/classes2.dex" to byteArrayOf(3),
        )
        val cold = output()
        cache.materialize("main", key, cold) {
            files.forEach { (path, bytes) ->
                val file = cold.resolve(path)
                file.parentFile!!.mkdirs()
                file.writeBytes(bytes)
            }
            cold.resolve("java-library-1").mkdir()
        }
        assertTrue(cold.deleteRecursively())
        repeat(2) {
            val warm = output()
            ProjectCompilationCache(directory, observer).materialize("main", key, warm) { error("Unexpected rebuild") }
            assertTrue(warm.resolve("java-library-1").isDirectory)
            files.forEach { (path, bytes) -> assertArrayEquals(bytes, warm.resolve(path).readBytes()) }
            warm.resolve("app-dex/classes.dex").writeText("local change")
        }
        assertEquals(listOf("main" to false, "main" to true, "main" to true), events)
    }

    @Test fun noVerifiedScopeBypassesBothReadsAndWrites() {
        repeat(2) { build(id = null) }
        assertFalse(directory.exists())
        assertEquals(listOf("main" to false, "main" to false), events)
    }

    @Test fun damagedTruncatedOrMisplacedEntriesRecompileWithoutStaleFiles() {
        build()
        val original = entry.readBytes()
        val damaged = original.copyOf()
        damaged[damaged.lastIndex - 36] = 0
        for (bytes in listOf(damaged, original.copyOf(25), original + byteArrayOf(0))) {
            entry.writeBytes(bytes)
            build()
            assertEquals("main" to false, events.last())
            assertArrayEquals(original, entry.readBytes())
        }
        entry.copyTo(directory.resolve("main-$second.bin"))
        build(id = second)
        assertEquals("main" to false, events.last())
        entry.copyTo(directory.resolve("test-$key.bin"))
        build(stage = "test")
        assertEquals("test" to false, events.last())
        build()
        assertEquals("main" to true, events.last())
    }

    @Test fun malformedEntryCannotEscapeBuildDirectory() {
        assertTrue(directory.mkdir())
        DataOutputStream(entry.outputStream()).use {
            it.writeUTF("../outside")
            it.writeLong(3)
            it.writeBytes("bad")
        }
        val result = build()
        assertFalse(result.parentFile!!.resolve("outside").exists())
        assertEquals(listOf("main" to false), events)
    }

    @Test fun incompleteFailedAndInterruptedBuildsPublishNothing() {
        val partial = output()
        cache.materialize("main", key, partial) {
            partial.resolve("tmp.class").writeText("no dex")
            false
        }
        assertThrows(IllegalStateException::class.java) {
            cache.materialize("main", key, output()) { error("Kotlin compilation failed") }
        }
        val cancelled = output()
        try {
            assertThrows(InterruptedException::class.java) {
                cache.materialize("main", key, cancelled) {
                    cancelled.resolve("classes.dex").writeText("interrupted")
                    Thread.currentThread().interrupt()
                    true
                }
            }
        } finally {
            Thread.interrupted()
        }
        assertTrue(directory.listFiles().isNullOrEmpty())
        build()
        assertEquals("main" to false, events.last())
    }

    @Test fun countAndByteBudgetsEvictOlderEntriesWithoutChangingActiveBuilds() {
        val limited = ProjectCompilationCache(directory, observer, maxEntries = 2)
        val active = build(limited)
        build(limited, second)
        assertTrue(entry.setLastModified(1_700_000_000_000L))
        build(limited, third)
        assertFalse(entry.exists())
        assertEquals(key, active.resolve("classes.dex").readText())
        assertEquals(2, directory.listFiles()!!.size)
        val size = directory.listFiles()!!.first().length()
        val small = ProjectCompilationCache(directory, observer, maxBytes = size)
        build(small)
        assertEquals(listOf(entry), directory.listFiles()!!.toList())
        assertTrue(entry.delete())
        val tooSmall = ProjectCompilationCache(directory, observer, maxBytes = size - 1)
        build(tooSmall)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun concurrentBuildersSeeOnlyCompleteEntries() {
        val pool = Executors.newFixedThreadPool(2)
        val started = CountDownLatch(2)
        val publish = CountDownLatch(1)
        val destinations = listOf(output(), output())
        try {
            val futures = destinations.mapIndexed { index, dest ->
                pool.submit {
                    ProjectCompilationCache(directory).materialize("main", key, dest) {
                        dest.resolve("class").writeText(index.toString())
                        started.countDown()
                        check(publish.await(10, TimeUnit.SECONDS))
                        dest.resolve("dex").writeText(index.toString())
                        true
                    }
                }
            }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            assertFalse(entry.exists())
            publish.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
            val restored = output()
            cache.materialize("main", key, restored) { error("Unexpected miss") }
            assertEquals(restored.resolve("class").readText(), restored.resolve("dex").readText())
            assertEquals(listOf(entry), directory.listFiles()!!.toList())
        } finally {
            publish.countDown()
            pool.shutdownNow()
        }
    }
}
