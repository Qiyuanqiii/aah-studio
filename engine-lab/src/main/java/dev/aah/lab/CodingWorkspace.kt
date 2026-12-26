package dev.aah.lab

import android.content.Context
import dev.aah.lab.compiler.DeviceCompiler
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

class CodingWorkspace(
    private val context: Context,
    val directory: File,
    seedCheckout: Boolean = false,
    private val protectFileClearing: Boolean = false,
    private val report: (String) -> Unit,
) : SampleTools {
    private val compiler = DeviceCompiler(context)
    private val root = directory.canonicalFile

    init {
        val appData = context.dataDir.canonicalFile
        require(root != appData && root.toPath().startsWith(appData.toPath())) { "工作区须位于应用私有目录" }
        synchronized(projectLock) {
            check(root.isDirectory || root.mkdirs()) { "无法创建工作区" }
            if (seedCheckout) seedCheckoutProject()
        }
    }

    override fun readSource(): String = synchronized(projectLock) {
        val source = projectFile(DeviceCompiler.SOURCE_PATH)
        val tests = projectFile(DeviceCompiler.TEST_PATH)
        val content = "${DeviceCompiler.SOURCE_PATH}\n${readProjectFile(source)}\n" +
            "${DeviceCompiler.TEST_PATH}\n${readProjectFile(tests)}"
        report("read_source · ${source.name}、${tests.name}")
        content
    }

    override fun patchSource(oldText: String, newText: String): String = synchronized(projectLock) {
        require(oldText.isNotBlank() && oldText.length <= 2048 && newText.length <= 2048) { "替换文本长度无效" }
        val source = projectFile(DeviceCompiler.SOURCE_PATH)
        val current = readProjectFile(source)
        val offset = current.indexOf(oldText)
        require(offset >= 0 && offset == current.lastIndexOf(oldText)) { "旧文本需要在主源码中唯一匹配" }
        val next = current.replaceRange(offset, offset + oldText.length, newText)
        require(next != current) { "替换前后内容相同" }
        saveFile(source, next)
        report("patch_source · ${source.name}")
        "已保存 ${DeviceCompiler.SOURCE_PATH}。"
    }

    override fun listFiles(): String = synchronized(projectLock) {
        files().map { it.relativeTo(root).invariantSeparatorsPath }.sorted().joinToString("\n")
    }

    override fun readFile(path: String): String = synchronized(projectLock) {
        val content = readProjectFile(projectFile(path))
        report("read_file · $path")
        content
    }

    override suspend fun runScript(script: String, path: String): String = runScriptWithReceipt(script, path).text

    override suspend fun runScriptWithReceipt(script: String, path: String): ProjectScriptResult =
        runProjectScriptWithReceipt(context, script, if (path.isEmpty()) "" else readFile(path))

    override fun writeFile(path: String, content: String): String = synchronized(projectLock) {
        val target = projectFile(path)
        saveFile(target, content)
        report("write_file · $path")
        "已保存 $path"
    }

    private fun files() = root.walkTopDown()
        .onEnter { it == it.canonicalFile }
        .filter { SOURCE_PATH.matches(it.relativeTo(root).invariantSeparatorsPath) && it.isFile && it == it.canonicalFile }

    private fun saveFile(file: File, content: String) {
        if (protectFileClearing && content.isBlank() && file.isFile)
            checkFileClearing(file.name, readProjectFile(file), content)
        val bytes = content.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_SOURCE_BYTES) { "每个源码文件上限为 12 KiB" }
        val existing = files().toList()
        require(file in existing || existing.size < 32) { "最多支持 32 个源码文件" }
        require(existing.sumOf { it.length() } - file.length() + bytes.size <= 192 * 1024) { "工程超过 192 KiB" }
        val parent = requireNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs()) { "无法创建源码目录" }
        val temporary = Files.createTempFile(parent.toPath(), ".edit-", ".tmp").toFile()
        try {
            temporary.writeBytes(bytes)
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temporary.delete() }
    }

    override fun compileTest(): String = synchronized(projectLock) {
        val result = compiler.testProject(root)
        report("compile_test · ${result.output}")
        check(result.passed) { result.output }
        result.output
    }

    private fun seedCheckoutProject() {
        val source = projectFile(DeviceCompiler.SOURCE_PATH)
        val tests = projectFile(DeviceCompiler.TEST_PATH)
        if (source.isFile && tests.isFile) return
        val staged = Files.createTempDirectory(root.toPath(), ".checkout-seed-").toFile()
        try {
            compiler.seedProject(staged)
            for (file in listOf(source, tests)) {
                if (file.isFile) continue
                check(!file.exists()) { "工程文件路径被占用 ${file.name}" }
                val parent = requireNotNull(file.parentFile)
                check(parent.isDirectory || parent.mkdirs()) { "无法创建工程目录" }
                val seed = File(staged, file.relativeTo(root).path)
                Files.move(seed.toPath(), file.toPath(), ATOMIC_MOVE)
            }
        } finally {
            staged.deleteRecursively()
        }
    }

    private fun projectFile(path: String): File {
        require(SOURCE_PATH.matches(path)) {
            "使用 src/main/kotlin 或 src/test/kotlin 下的 .kt 路径，或 src/main/java 或 src/test/java 下的 .java 路径"
        }
        val expected = File(root, path)
        require(expected.canonicalFile == expected && expected.toPath().startsWith(root.toPath())) { "工程文件路径无效 $path" }
        return expected
    }

    private fun readProjectFile(file: File): String {
        check(file.isFile && file.length() <= MAX_SOURCE_BYTES) { "工程文件无效 ${file.name}" }
        return file.readText()
    }

    private companion object {
        const val MAX_SOURCE_BYTES = 12 * 1024
        const val PACKAGE_AND_NAME = "(?:[A-Za-z_][A-Za-z0-9_]*/){0,14}[A-Za-z_][A-Za-z0-9_]*"
        val SOURCE_PATH = Regex("src/(?:main|test)/(?:java/$PACKAGE_AND_NAME\\.java|kotlin/$PACKAGE_AND_NAME\\.kt)")
        val projectLock = Any()
    }
}
