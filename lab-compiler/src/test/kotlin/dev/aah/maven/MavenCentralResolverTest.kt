package dev.aah.maven

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MavenCentralResolverTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun inheritsManagedBomVersionAndKeepsModuleCompileScope() = runBlocking {
        install("parent", """
            <packaging>pom</packaging>
            <properties><bomVersion>1</bomVersion></properties>
            <dependencyManagement><dependencies>
                ${dependency("bom", "\${bomVersion}", "<type>pom</type><scope>import</scope>")}
            </dependencies></dependencyManagement>
        """, jar = false)
        install("bom", """
            <packaging>pom</packaging>
            <properties><depVersion>2</depVersion></properties>
            <dependencyManagement><dependencies>
                ${dependency("managed", "\${depVersion}")}
            </dependencies></dependencyManagement>
        """, jar = false)
        install("project", """
            <parent><groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version></parent>
            <dependencies>
                ${dependency("managed", extra = "<scope>runtime</scope>")}
                ${dependency("direct", "1", """<exclusions><exclusion><groupId>fixture</groupId><artifactId>ignored</artifactId></exclusion></exclusions>""")}
                ${dependency("ignored", "1", "<optional>true</optional>")}
            </dependencies>
        """)
        install("managed", version = "2")
        install("direct", "<dependencies>${dependency("ignored", "1")}</dependencies>")
        install("ignored")
        val resolver = MavenCentralResolver(temporary.root)

        val resolved = resolver.resolveGroups(mapOf(":app" to listOf("fixture:project:1"), ":core" to listOf("fixture:managed:2")))

        assertEquals(mapOf("fixture:project:1" to true, "fixture:managed:2" to false, "fixture:direct:1" to true),
            resolved.getValue(":app").associate { it.coordinate to it.compileVisible })
        assertEquals("fixture:managed:2", resolved.getValue(":core").single().coordinate)
        assertTrue(resolved.getValue(":core").single().compileVisible)
    }

    @Test fun rejectsVersionConflictAndUnpinnedRequests() {
        install("library")
        val resolver = MavenCentralResolver(temporary.root)
        val conflict = assertThrows(IllegalStateException::class.java) {
            runBlocking { resolver.resolveGroups(mapOf(":app" to listOf("fixture:library:1"), ":core" to listOf("fixture:library:2"))) }
        }
        assertTrue(conflict.message.orEmpty().contains("需要 fixture:library:1"))
        assertTrue(conflict.message.orEmpty().contains("需要 fixture:library:2"))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { resolver.resolve(listOf("fixture:library:[1,3)")) }
        }
        assertEquals(emptyList<MavenArtifact>(), runBlocking {
            resolver.resolve(listOf("fixture:library:1"), providedVersions = mapOf("fixture:library" to "1"))
        })
    }

    @Test fun rejectsProfilesThatSupplyRuntimeDependencies() {
        install("profiled", """
            <profiles><profile><id>runtime-extension</id><dependencies>
                ${dependency("additional", "1")}
            </dependencies></profile></profiles>
        """)
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { MavenCentralResolver(temporary.root).resolve(listOf("fixture:profiled:1")) }
        }
        assertTrue(error.message.orEmpty().contains("runtime-extension"))
    }

    @Test fun allowsOnlyTheFixedHttpsMirrorAndSeparatesItsCache() = runBlocking {
        val cache = temporary.root
        for (repository in listOf("http://maven.aliyun.com/repository/central", "https://example.com/maven2")) {
            assertThrows(IllegalArgumentException::class.java) { MavenCentralResolver(cache, repository) }
        }
        install("mirrored", cacheVersion = "v1-aliyun")
        val artifacts = MavenCentralResolver(cache, MavenCentralResolver.ALIYUN_CENTRAL).resolve(listOf("fixture:mirrored:1"))
        assertTrue(artifacts.single().jar.toPath().startsWith(cache.resolve("v1-aliyun").toPath()))
    }

    private fun dependency(artifact: String, version: String? = null, extra: String = "") = """
        <dependency><groupId>fixture</groupId><artifactId>$artifact</artifactId>
        ${version?.let { "<version>$it</version>" }.orEmpty()}$extra</dependency>
    """

    private fun install(
        artifact: String, content: String = "", version: String = "1", jar: Boolean = true, cacheVersion: String = "v1",
    ) {
        val dir = File(temporary.root, "$cacheVersion/fixture/$artifact/$version").apply { mkdirs() }
        val pom = File(dir, "$artifact-$version.pom").apply {
            writeText("""<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>
                <groupId>fixture</groupId><artifactId>$artifact</artifactId><version>$version</version>$content</project>""")
        }
        recordHash(pom)
        if (jar) {
            val file = File(dir, "$artifact-$version.jar")
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("fixture.txt"))
                zip.write(byteArrayOf(1))
                zip.closeEntry()
            }
            recordHash(file)
        }
    }

    private fun recordHash(file: File) {
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        File(file.path + ".sha256").writeText(hash)
    }
}
