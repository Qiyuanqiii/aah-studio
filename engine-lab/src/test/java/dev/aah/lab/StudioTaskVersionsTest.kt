package dev.aah.lab

import dev.aah.lab.StudioTaskVersionKind.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioTaskVersionsTest {
    @get:Rule val temp = TemporaryFolder()
    private val library by lazy { StudioLibrary(temp.newFolder("library")) }
    private fun root(n: Int) = StudioProjectRoot.newGrant("demo-$n", "Demo", "content://fixture/tree/$n", 1L)
    private val primary = root(1)
    private val scope = StudioTaskScope(TaskMode.PROJECT, primary.uri, "https://fixture.invalid", "model")
    private val run = StudioRun(RunKind.MODEL, primary.name, ApprovalMode.REQUEST)
    private val task = StudioTaskRecord(scope, "Deliver", run = run)

    private fun text(path: String, record: StudioTaskRecord = task) =
        library.save(primary.uri, primary.name, record, null, texts = mapOf(path to "Contents of $path"))

    private fun apk(record: StudioTaskRecord, root: StudioProjectRoot): StudioVersion {
        val file = temp.newFile("${root.id}.apk").apply { writeText("Fixture for ${root.id}") }
        return library.save(root.uri, root.name, record, null, outputs = mapOf("demo.apk" to file),
            packageName = "dev.example.demo", expectedApk = file.inputStream().studioHash())
    }

    @Test fun presentingAAgainAfterBOpensTheOriginalFile() {
        val a = text("a.html")
        val b = text("b.html")
        val entries = library.list()
        assertEquals(listOf(b.id, a.id), entries.map { it.id })
        val second = run.withFacts("files" to a.id).withFacts("files" to b.id)
        assertEquals(b.id, taskVersions(task.copy(run = second), entries).single().versionId)
        // Re-presenting unchanged files reuses their existing archive.
        val link = taskVersions(task.copy(run = second.withFacts("files" to a.id)), entries).single()
        assertEquals(StudioTaskVersion(FILES, a.id), link)
        val opened = entries.single { it.id == link.versionId }
        assertEquals("Contents of a.html", library.file(opened, "a.html").readText())
    }

    @Test fun packageAndFilesKeepSeparateTargetsEvenIfOneIsUnavailable() {
        val build = apk(task, primary)
        val files = text("report.html")
        val both = run.withFacts("files" to files.id, "version" to build.id, "apk" to build.files.getValue("demo.apk"))
        val fileLink = StudioTaskVersion(FILES, files.id)
        assertEquals(listOf(StudioTaskVersion(APK, build.id), fileLink),
            taskVersions(task.copy(run = both), library.list()))
        val mismatch = task.copy(run = both.withFacts("apk" to studioDigest("different build")))
        assertEquals(listOf(StudioTaskVersion(APK, null), fileLink), taskVersions(mismatch, library.list()))
        val swapped = task.copy(run = run.withFacts("version" to files.id, "files" to build.id))
        assertEquals(listOf(StudioTaskVersion(APK, null), StudioTaskVersion(FILES, null)),
            taskVersions(swapped, library.list()))
    }

    @Test fun onlyLegacyTasksWithoutPointersCanUseTheNewestRelatedVersion() {
        text("older.html")
        val keep = text("keep.html")
        val removed = text("removed.html")
        val unrelated = text("keep.html", task.forNext("Next turn", scope, false))
        library.remove(removed)
        val entries = library.list()
        for (id in listOf(removed.id, unrelated.id)) {
            val selected = task.copy(run = run.withFacts("files" to id))
            assertEquals(listOf(StudioTaskVersion(FILES, null)), taskVersions(selected, entries))
        }
        assertEquals(listOf(StudioTaskVersion(LEGACY, keep.id)), taskVersions(task.copy(run = null), entries))
        assertTrue(taskVersions(task.copy(run = null), listOf(unrelated)).isEmpty())
    }

    @Test fun sameNameProjectsResolveOnlyTheirOwnRecordedPackages() {
        val secondary = root(2)
        val cross = task.copy(projects = StudioTaskProjects(primary, listOf(secondary)))
        val a = apk(cross, primary)
        val b = apk(cross, secondary)
        val primaryKey = crossProjectFact(primary.id, "version")
        val secondaryKey = crossProjectFact(secondary.id, "version")
        val both = run.withFacts(secondaryKey to b.id, primaryKey to a.id)
        val first = StudioTaskVersion(APK, a.id, primary)
        assertEquals(listOf(first, StudioTaskVersion(APK, b.id, secondary)),
            taskVersions(cross.copy(run = both), library.list()))
        assertEquals(listOf(first, StudioTaskVersion(APK, null, secondary)),
            taskVersions(cross.copy(run = both.withFacts(secondaryKey to a.id)), library.list()))
    }
}
