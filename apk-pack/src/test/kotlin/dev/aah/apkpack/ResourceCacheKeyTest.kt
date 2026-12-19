package dev.aah.apkpack

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResourceCacheKeyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun digestDependsOnOrderedBytesEvenForIdenticalNamesAndTimestamps() {
        val first = File(temp.newFolder(), "same.aar").apply { writeText("abc") }
        val second = File(temp.newFolder(), "same.aar").apply { writeText("def") }
        val original = resourceCacheKey(listOf(first, second), fixtureTools)
        assertNotEquals(original, resourceCacheKey(listOf(second, first), fixtureTools))
        assertNotEquals(original, resourceCacheKey(listOf(first), fixtureTools))
        val copy = first.copyTo(File(temp.newFolder(), "same.aar"))
        assertEquals(original, resourceCacheKey(listOf(copy, second), fixtureTools))
        val modified = first.lastModified()
        first.writeText("xyz")
        assertTrue(first.setLastModified(modified))
        assertNotEquals(original, resourceCacheKey(listOf(first, second), fixtureTools))
    }

    @Test fun toolVersionsAbiClasspathAndArgumentBoundariesParticipate() {
        val original = resourceCacheKey(emptyList(), fixtureTools)
        val changes = listOf(
            fixtureTools.copy(abi = "x86_64"),
            fixtureTools.copy(sdkRevision = "new SDK"),
            fixtureTools.copy(runtimeRevision = "new runtime"),
            fixtureTools.copy(aapt2 = "new executable"),
            fixtureTools.copy(libraries = "new native libraries"),
            fixtureTools.copy(mergerJars = fixtureTools.mergerJars + ("tool.jar" to "v2")),
            fixtureTools.copy(mergerJars = fixtureTools.mergerJars.entries.reversed().associate { it.toPair() }),
            fixtureTools.copy(compileArguments = fixtureTools.compileArguments + "--legacy"),
        )
        changes.forEach { assertNotEquals(original, resourceCacheKey(emptyList(), it)) }
        assertNotEquals(
            resourceCacheKey(emptyList(), fixtureTools.copy(compileArguments = listOf("a", "bc"))),
            resourceCacheKey(emptyList(), fixtureTools.copy(compileArguments = listOf("ab", "c"))),
        )
    }

    @Test fun onlyInstalledSdkInputsCanUseTheSharedCache() {
        val sdk = temp.newFolder().canonicalFile
        val android = File(sdk, "android.jar").apply { createNewFile() }
        val archive = File(sdk, "aar/000/first.aar").apply { parentFile!!.mkdirs(); createNewFile() }
        val projectJar = temp.newFile("android.jar")
        val local = File(sdk, "aar-other/first.aar").apply { parentFile!!.mkdirs(); createNewFile() }
        assertTrue(isBundledResourceSet(sdk, android, listOf(archive)))
        assertFalse(isBundledResourceSet(sdk, projectJar, listOf(archive)))
        assertFalse(isBundledResourceSet(sdk, android, listOf(archive, local)))
        assertFalse(isBundledResourceSet(sdk, android, listOf(File(sdk, "aar/../aar-other/first.aar"))))
        assertFalse(isBundledResourceSet(sdk, android, emptyList()))
    }
}

internal val fixtureTools = ResourceTools(
    abi = "arm64-v8a",
    sdkRevision = "sdk",
    runtimeRevision = "runtime",
    aapt2 = "aapt2",
    libraries = "libs",
    mergerJars = linkedMapOf("tool.jar" to "v1", "dependency.jar" to "v1"),
    compileArguments = compileResourceArguments("<res>", "<output>"),
)
