package dev.aah.lab

import androidx.compose.ui.graphics.Color
import com.sun.management.ThreadMXBean
import java.io.File
import java.lang.management.ManagementFactory
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.TreeFormatter
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Local JDK 17 probe. Copy to the engine-lab JVM tests in two throwaway checkouts, see LOCAL_PERFORMANCE.md. */
class StudioLocalProbe {
    @get:Rule val tmp = TemporaryFolder()

    private fun <T> measure(name: String, load: () -> T, validate: (T) -> Unit) {
        val bean = (ManagementFactory.getThreadMXBean() as? ThreadMXBean)
            ?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }
        val nanos = mutableListOf<Long>()
        val allocated = mutableListOf<Long>()
        repeat(18) { round ->
            val before = bean?.currentThreadAllocatedBytes
            val start = System.nanoTime()
            val actual = load()
            val elapsed = System.nanoTime() - start
            val after = bean?.currentThreadAllocatedBytes
            validate(actual)
            if (round >= 7) {
                nanos += elapsed
                if (before != null && after != null) allocated += after - before
            }
        }
        println("LOCAL $name: ns=${nanos.sorted()[5]} bytes=${allocated.sorted().getOrNull(5) ?: "unknown"}")
    }

    @Test fun localWorkloads() {
        val input = tmp.newFolder()
        val files = (0 until 192).associate { i ->
            "app/src/main/kotlin/p${i % 8}/Example$i.kt" to when (i) {
                0 -> ""
                1 -> "// 共 256 个代码点 🙂\r\n".repeat(24000)
                else -> "package p${i % 8}\n" + "// 第 ${i} 组 ❤️ 🍰\r\nval value$i = $i\n".repeat(1 + i % 8)
            }
        }
        files.forEach { (path, text) -> input.resolve(path).apply { parentFile!!.mkdirs(); writeText(text) } }
        val archive = tmp.newFile("input.zip")
        ZipOutputStream(archive.outputStream()).use { out ->
            files.forEach { (path, text) ->
                out.putNextEntry(ZipEntry(path))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        val library = StudioLibrary(tmp.newFolder())
        val version = library.save("p", "v", null, SourceInput(files))
        val expected = "f8f55eddc8d05733061247eb79e04bafbc395ef4b744d5fa25822da6c889bdc2"
        measure("archive-scan", { SourceInput.read(input, emptyList()).fingerprint }) { check(it == expected) }
        measure("archive-zip", { SourceInput.read(archive, emptyList()).fingerprint }) { check(it == expected) }
        measure("archive-read", { library.sources(version) }) { check(it == files) }
        val sample = files.entries.drop(2).take(64).associate { it.toPair() }
        measure("archive-save", { library.save("p", "next", null, SourceInput(sample)) }) {
            check(it.previous == version.id && library.sources(it) == sample)
            library.remove(it)
        }

        val journal = ProjectChangeJournal(tmp.newFolder())
        val target = object : ProjectChangeJournal.Target {
            override fun image(path: String): ProjectChangeJournal.Image? = null
            override fun childNames(path: String) = emptyList<String>()
            override fun restore(path: String, expected: ProjectChangeJournal.Image, original: ProjectChangeJournal.Image?) =
                error("unexpected restore")
        }
        repeat(24) { i ->
            journal.edit("project", "task-$i", "edit").record(
                "app/Work$i.kt", null, ProjectChangeJournal.Image("file-$i", "值 $i"), target,
            ) {}
        }
        measure("journal-read", {
            (0 until 24).map { i -> journal.confirmedFiles("project", "task-$i") to journal.review("project", "task-$i") }
        }) { entries ->
            entries.forEachIndexed { i, (paths, changes) ->
                check(paths == listOf("app/Work$i.kt") && changes.single().after == "值 $i")
            }
        }

        val source = "fun main() { val a = 123; return } // 中文\n".repeat(1250)
        measure("highlight", { highlightedCode(source, Color.Red, Color.Blue, Color.Green) }) {
            check(it.text == source && it.spanStyles.size == 6250)
        }
        val fence = "```kt\nval n = 1\n```\n"
        val reply = ("结果 **通过**：`n`\n" + fence).repeat(300)
        measure("reply-blocks", { replyBlocks(reply) }) {
            check(it.size == 600 && it.count { block -> block.code && block.content == "val n = 1" } == 300)
        }

        val project = tmp.newFolder()
        val cache = tmp.newFolder()
        seedHistory(project)
        fun File.entry() = GitStatusEntry(absolutePath, name, isDirectory, if (isFile) length() else null)
        measure("git-log", {
            ProjectGitStatus(cache, { parent -> File(parent.id).listFiles()!!.map { it.entry() } },
                { File(it.id).inputStream() }, {}).log(project.entry(), 10, 0)
        }) { check(it.commits.single().subject == "sample") }
    }

    // Write a single deterministic loose commit, without staging files, consulting
    // user ignore rules or invoking a commit command that could run local hooks.
    private fun seedHistory(project: File) {
        val metadata = project.resolve(".git").apply { check(mkdir()) }
        ObjectInserter.Formatter().use { formatter ->
            fun store(type: Int, bytes: ByteArray): ObjectId {
                val id = formatter.idFor(type, bytes)
                val file = metadata.resolve("objects/${id.name.take(2)}/${id.name.drop(2)}")
                file.parentFile!!.mkdirs()
                DeflaterOutputStream(file.outputStream()).use { out ->
                    out.write("${Constants.typeString(type)} ${bytes.size}\u0000".toByteArray())
                    out.write(bytes)
                }
                return id
            }

            val tree = TreeFormatter()
            repeat(384) { i ->
                val name = "f${i.toString().padStart(3, '0')}.kt"
                val blob = store(Constants.OBJ_BLOB, "val i = $i\n".toByteArray())
                tree.append(name, FileMode.REGULAR_FILE, blob)
            }
            val person = PersonIdent("Test", "local@example.invalid", Instant.EPOCH, ZoneOffset.UTC)
            val commit = CommitBuilder().apply {
                setTreeId(store(Constants.OBJ_TREE, tree.toByteArray()))
                setAuthor(person)
                setCommitter(person)
                setMessage("sample\n")
            }
            val tip = store(Constants.OBJ_COMMIT, commit.build())
            metadata.resolve("HEAD").writeText("${tip.name}\n")
        }
    }
}
