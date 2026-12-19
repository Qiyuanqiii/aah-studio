package dev.aah.apkpack

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DependencyResourceCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("cache") }
    private val work by lazy { temp.newFolder("work") }
    private val key = "a".repeat(64)

    @After fun allowTemporaryFolderCleanupOnWindows() {
        temp.root.walk().filter(File::isFile).forEach { it.setWritable(true) }
    }

    @Test fun coldAndWarmImagesPreserveOverlayOrderAndUseFreshLinkedSymbols() = runBlocking {
        val archives = (0..31).map { index ->
            aar(index, if (index == 31) null else "res/values/strings.xml")
        }
        val cache = DependencyResourceCache(root)
        var compileCount = 0
        val project = temp.newFolder("project")

        suspend fun prepare(warm: Boolean, value: String) {
            val working = temp.newFolder()
            val events = mutableListOf<Pair<String, Boolean>>()
            fun observe(label: String, reused: Boolean) { events.add(label to reused) }
            cache.use(working, { resourceCacheKey(archives, fixtureTools) }, { image ->
                compileLibraries(image, archives, { _, file -> file.readText() }, ::observe) { _, res, compiled ->
                    // Simulate only AAPT2's per-library output. Linking and real binaries run on device.
                    compileCount++
                    File(res, "values/strings.xml").copyTo(compiled)
                }
            }) { image, hit ->
                assertEquals(warm, hit)
                val libraries = resourceLibraries(image, archives)
                assertEquals((0..31).map { "dev.fixture.lib$it" }, libraries.map { it.namespace })
                val overlays = libraryOverlays(libraries, hit, ::observe)
                assertEquals(List(31) { "aar" to warm }, events)
                assertEquals((30 downTo 0).map { "library-$it" }, overlays.map { it.readText() })
                val assets = File(working, "assets")
                mergeAssets(libraries, project, assets)
                assertEquals(if (warm) "project" else "library-0", File(assets, "winner").readText())
                val symbols = File(working, "R.txt").apply { writeText("int string title $value\n") }
                val generated = writeLibraryResourceSources(libraries, symbols, File(working, "java"), "dev.project")
                assertEquals(32, generated.size)
                assertTrue(generated.all { "int title = $value;" in it.readText() })
                assertFalse(image.walk().any { it.name in setOf("res", "classes.jar", "java", "resources.apk") })
                assertEquals("library-0", File(image, "library-0/assets/winner").readText())
            }
        }

        prepare(false, "0x7f010001")
        File(project, "assets/winner").apply { parentFile!!.mkdirs(); writeText("project") }
        File(project, "res/values/strings.xml").apply { parentFile!!.mkdirs(); writeText("changed") }
        prepare(true, "0x7f020001")
        assertEquals(31, compileCount)
    }

    @Test fun corruptionMissingToolsAndUnexpectedFilesRebuildTheWholeImage() = runBlocking {
        val cache = DependencyResourceCache(root)
        var builds = 0
        suspend fun prepare(expectHit: Boolean): File = cache.use(work, { key }, { image ->
            builds++
            File(image, "compiled.zip").writeText("known")
            File(image, "tool.jar").writeText("tool")
        }) { image, hit ->
            assertEquals(expectHit, hit)
            assertEquals("known", File(image, "compiled.zip").readText())
            assertEquals("tool", File(image, "tool.jar").readText())
            assertEquals(2, image.listFiles()!!.size)
            image
        }
        val original = prepare(false)
        assertEquals(original, prepare(true))
        File(original, "compiled.zip").apply { assertTrue(setWritable(true)); writeText("other") }
        File(prepare(false), "tool.jar").apply { assertTrue(setWritable(true)); assertTrue(delete()) }
        File(prepare(false), "extra").writeText("unexpected")
        prepare(false)
        prepare(true)
        assertEquals(4, builds)
        assertEquals(1, root.listFiles()!!.size)
    }

    @Test fun concurrentConsumersSharePublicationAndAnUpgradeCannotDeleteAnActiveImage() = runBlocking {
        withTimeout(10_000) {
            val started = CompletableDeferred<Unit>()
            val publish = CompletableDeferred<Unit>()
            val reading = CompletableDeferred<File>()
            val release = CompletableDeferred<Unit>()
            val first = async {
                DependencyResourceCache(root).use(work, { key }, { image ->
                    File(image, "compiled.zip").writeText("old")
                    started.complete(Unit)
                    publish.await()
                }) { image, hit ->
                    assertFalse(hit)
                    reading.complete(image)
                    release.await()
                    assertEquals("old", File(image, "compiled.zip").readText())
                }
            }
            started.await()
            val second = async {
                DependencyResourceCache(root).use(work, { key }, { error("duplicate compilation") }) { image, hit ->
                    assertTrue(hit)
                    assertEquals(reading.await(), image)
                }
            }
            publish.complete(Unit)
            val original = reading.await()
            second.await()
            val newKey = "b".repeat(64)
            suspend fun upgraded(expectedHit: Boolean) {
                DependencyResourceCache(root).use(work, { newKey }, { image ->
                    File(image, "compiled.zip").writeText("new")
                }) { image, hit ->
                    assertEquals(expectedHit, hit)
                    assertEquals("new", File(image, "compiled.zip").readText())
                }
            }
            upgraded(false)
            assertTrue(original.isDirectory)
            release.complete(Unit)
            first.await()
            upgraded(false)
            upgraded(true)
            assertFalse(original.exists())
            assertEquals(1, root.listFiles()!!.size)
        }
    }

    @Test fun failedCancelledAndChangingInputsNeverPublishPartialResults() = runBlocking {
        val cache = DependencyResourceCache(root)
        val started = CompletableDeferred<Unit>()
        val cancelled = launch {
            cache.use(work, { key }, { image ->
                File(image, "partial").writeText("unfinished")
                started.complete(Unit)
                awaitCancellation()
            }) { _, _ -> error("cancelled image consumed") }
        }
        started.await()
        cancelled.cancelAndJoin()
        val attempted = mutableListOf<Pair<String, Boolean>>()
        val archive = aar(0, "res/values/strings.xml")
        val failed = runCatching {
            cache.use(work, { key }, { image ->
                compileLibraries(image, listOf(archive), { _, _ -> "dev.fixture" }, { stage, hit ->
                    attempted.add(stage to hit)
                }) { _, _, output ->
                    output.writeText("unfinished")
                    error("compile failed")
                }
            }) { _, _ -> error("failed image consumed") }
        }
        assertEquals("compile failed", failed.exceptionOrNull()?.message)
        assertEquals(listOf("aar" to false), attempted)
        var current = key
        val changed = runCatching {
            cache.use(work, { current }, { image ->
                File(image, "compiled.zip").writeText("old")
                current = "c".repeat(64)
            }) { _, _ -> error("stale image consumed") }
        }
        assertTrue(changed.exceptionOrNull() is IllegalStateException)
        assertTrue(root.listFiles()!!.isEmpty())
        assertTrue(work.listFiles()!!.isEmpty())
        cache.use(work, { key }, { File(it, "complete").writeText("ok") }) { _, hit -> assertFalse(hit) }
    }

    @Test fun oversizedAndProjectInputsStayPrivateAndAreRemovedOnReturn() = runBlocking {
        val cache = DependencyResourceCache(root, maxBytes = 8)
        for (id in listOf(key, null)) {
            cache.use(work, { id }, { image ->
                File(image, "output").writeText(if (id == null) "local" else "too large")
            }) { image, hit ->
                assertFalse(hit)
                assertEquals(work, image.parentFile)
            }
        }
        assertTrue(root.listFiles()!!.isEmpty())
        assertTrue(work.listFiles()!!.isEmpty())
    }

    @Test fun unsafeLibraryPathsCannotWriteOutsideStaging() = runBlocking {
        val archive = aar(0, "res/../../../escaped")
        val result = runCatching {
            DependencyResourceCache(root).use(work, { key }, { image ->
                compileLibraries(image, listOf(archive), { _, _ -> "dev.fixture" }, { _, _ -> error("invalid") }) { _, _, _ ->
                    error("invalid")
                }
            }) { _, _ -> error("unexpected cache entry") }
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertTrue(work.listFiles()!!.isEmpty())
        assertTrue(root.listFiles()!!.isEmpty())
    }

    private fun aar(index: Int, resource: String?): File = temp.newFile("library-$index.aar").apply {
        ZipOutputStream(outputStream()).use { zip ->
            fun entry(name: String, contents: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(contents.toByteArray())
                zip.closeEntry()
            }
            entry("AndroidManifest.xml", "dev.fixture.lib$index")
            entry("R.txt", "int string title 0x00000000\n")
            entry("assets/winner", "library-$index")
            entry("classes.jar", "ignored")
            if (resource != null) entry(resource, "library-$index")
        }
    }
}
