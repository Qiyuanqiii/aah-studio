package dev.aah.lab.compiler

import android.content.Context
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.Diagnostic
import com.android.tools.r8.DiagnosticsHandler
import com.android.tools.r8.OutputMode
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import org.eclipse.jdt.core.compiler.batch.BatchCompiler

data class BundledCounterCompilation(val dex: List<File>, val tests: DeviceCompiler.Result)

class DeviceCompiler(context: Context) {
    private val appContext = context.applicationContext

    data class Result @JvmOverloads constructor(
        val stage: String,
        val passed: Boolean,
        val testsRun: Int,
        val failures: Int,
        val output: String,
        val noTests: Boolean = false,
    )

    fun seedProject(workspace: File) {
        val source = projectFile(workspace, SOURCE_PATH)
        val test = projectFile(workspace, TEST_PATH)
        source.parentFile?.mkdirs()
        test.parentFile?.mkdirs()
        source.writeText(SOURCE_PREFIX + "subtotal + discount" + SOURCE_SUFFIX)
        test.writeText(TEST_SOURCE)
    }

    fun test(workspace: File): Result = runProject {
        val root = workspaceRoot(workspace)
        val source = readProjectFile(root, SOURCE_PATH)
        val test = readProjectFile(root, TEST_PATH)
        require(acceptsSource(source)) {
            "Checkout.java allows changes to the integer return expression using subtotal and discount."
        }
        require(test == TEST_SOURCE) { "CheckoutTest.java differs from the lab's fixed test suite." }
        SourceSet(
            Sources(java = listOf(SourceFile("lab/sample/Checkout.java", source.toByteArray()))),
            Sources(java = listOf(SourceFile("lab/sample/CheckoutTest.java", test.toByteArray()))),
        )
    }

    fun testProject(workspace: File): Result = runProject {
        val project = workspaceRoot(workspace)
        val budget = SourceBudget()
        fun sources(folder: String) = Sources(
            java = collectSources(projectFile(project, "$folder/java"), "java", budget),
            kotlin = collectSources(projectFile(project, "$folder/kotlin"), "kt", budget),
        )
        SourceSet(sources("src/main"), sources("src/test")).also {
            require(it.javaCount + it.kotlinCount > 0) { "No Java or Kotlin source files found." }
        }
    }

    internal fun compileComposeApp(
        appDirectory: File,
        workDirectory: File,
        sdk: ComposeSdk,
        generatedSources: List<File>,
        minSdk: Int,
        dependencies: ComposeBuildDependencies,
    ): ComposeCompilation {
        val appRoot = workspaceRoot(appDirectory)
        val build = Files.createTempDirectory(workspaceRoot(workDirectory).toPath(), "compose-classes-").toFile()
        require(minSdk >= 30) { "The offline Compose SDK requires minSdk 30 or later." }
        require(generatedSources.all { it.name == "R.java" && it.isFile }) { "Invalid generated Android R.java." }

        val main = composeSources(appRoot, "main")
        require(main.kotlin.isNotEmpty()) { "No Kotlin sources found in app/src/main/kotlin or app/src/main/java." }
        val libraries = orderJavaLibraries(dependencies)
        val mavenJars = buildList {
            addAll(dependencies.mavenJars)
            addAll(dependencies.runtimeOnlyJars)
            for (library in libraries) {
                addAll(library.mavenJars)
                addAll(library.runtimeOnlyJars)
            }
        }.map(File::getCanonicalFile).distinct()
        val privateDirectory = appContext.dataDir.canonicalFile.toPath()
        require(mavenJars.all { it.isFile && it.extension == "jar" && it.toPath().startsWith(privateDirectory) }) {
            "Maven 依赖必须是应用私有目录中的 JAR 文件"
        }
        val runtimeEntries = prepareMavenRuntimeEntries(mavenJars, sdk, File(build, "maven-runtime"))
        val libraryClasses = compileJavaLibraries(libraries, appRoot, build)
        val resourceClasses = if (generatedSources.isEmpty()) emptyList() else {
            listOf(File(build, "resources").apply {
                check(mkdir())
                compileJava(generatedSources, this, sdk.androidJar, sdk.classpath)
            })
        }
        val toolchain = KotlinToolchain(appContext)
        val directLibraries = dependencies.projectDependencies.distinct().map(libraryClasses::getValue)
        val classpath = sdk.classpath + resourceClasses + directLibraries + dependencies.mavenJars.distinct()
        val mainClasses = compileSourceFiles(
            main, File(build, "main-classes"), sdk.androidJar, classpath, toolchain, compose = true,
        )
        val installedClasses = classFiles(mainClasses + resourceClasses).map { it.file }.toList()
        val libraryProgram = classFiles(libraryClasses.values.toList()).map { it.file }.toList()
        val projectDex = dexCompose(installedClasses + libraryProgram + mavenJars, sdk.classpath, sdk.androidJar, minSdk, File(build, "app-dex"))

        val tests = try {
            val testSources = composeSources(appRoot, "test")
            if (testSources.java.isEmpty() && testSources.kotlin.isEmpty()) null else runComposeTests(
                testSources, build, sdk, classpath, (classpath + libraryClasses.values + mavenJars).distinct(),
                mainClasses, projectDex, toolchain, minSdk,
            )
        } catch (error: InterruptedException) {
            throw error
        } catch (error: Exception) {
            Result("test", false, 0, 0, (error.message ?: error.javaClass.simpleName).replace(build.path, ".").take(TestIpc.MAX_OUTPUT))
        }
        return ComposeCompilation(projectDex, tests, runtimeEntries)
    }

    /**
     * The built-in first-run counter is a fixed Android platform Activity plus one pure Kotlin
     * source and two Java JUnit assertions. The caller must verify the exact packaged template.
     */
    fun compileBundledCounter(
        appDirectory: File,
        workDirectory: File,
        androidJar: File,
        generatedSources: List<File>,
        minSdk: Int,
    ): BundledCounterCompilation {
        val appRoot = workspaceRoot(appDirectory)
        val work = workspaceRoot(workDirectory)
        require(minSdk == 30 && androidJar.canonicalFile.parentFile == work && androidJar.isFile)
        require(generatedSources.size == 1 && generatedSources.all {
            it.name == "R.java" && it.isFile && it.canonicalFile.toPath().startsWith(work.toPath())
        }) { "Bundled counter needs its generated Android R.java." }
        val build = Files.createTempDirectory(work.toPath(), "counter-classes-").toFile()
        val main = composeSources(appRoot, "main")
        val tests = composeSources(appRoot, "test")
        require(main.kotlin.map(File::getName) == listOf("Counter.kt") &&
            main.java.map(File::getName) == listOf("MainActivity.java") &&
            tests.kotlin.isEmpty() && tests.java.map(File::getName) == listOf("CounterTest.java")) {
            "Unexpected sources in the bundled counter."
        }
        val javaApi = copyAsset(build, "java-api.jar")
        val toolchain = KotlinToolchain(appContext)
        val stdlib = toolchain.standardLibrary()
        // K2 sees only the tiny, pure counter; the Android Activity and generated R are
        // compiled by the existing ECJ path once Kotlin has produced the counter class.
        val kotlin = compileSourceFiles(SourceFiles(emptyList(), main.kotlin), File(build, "main-kotlin"),
            javaApi, listOf(stdlib), toolchain)
        val java = compileSourceFiles(SourceFiles(main.java + generatedSources, emptyList()), File(build, "main-java"),
            androidJar, kotlin + stdlib, null)
        val mainClasses = kotlin + java
        val dex = dexCompose(classFiles(mainClasses).map { it.file }.toList() + stdlib,
            emptyList(), androidJar, minSdk, File(build, "app-dex"))
        val junit = listOf(copyAsset(build, "junit-api.jar"), copyAsset(build, "hamcrest-api.jar"))
        val testClasspath = mainClasses + stdlib + junit
        val testClasses = compileSourceFiles(tests, File(build, "test-java"), javaApi, testClasspath, null)
        val result = runAndroidTests(testClasses, build, androidJar, testClasspath, dex, minSdk)
        return BundledCounterCompilation(dex, result)
    }

    private fun orderJavaLibraries(dependencies: ComposeBuildDependencies): List<JavaLibraryModule> {
        val modules = dependencies.javaLibraries.associateBy(JavaLibraryModule::name)
        require(modules.size == dependencies.javaLibraries.size) { "Java 库模块重复声明" }
        val sorted = linkedMapOf<String, JavaLibraryModule>()
        val visiting = mutableSetOf<String>()
        fun visit(name: String) {
            if (name in sorted) return
            checkInterrupted()
            val module = requireNotNull(modules[name]) { "未知的 Java 库模块 :$name" }
            require(visiting.add(name)) { "模块依赖出现循环：:$name" }
            module.projectDependencies.forEach(::visit)
            visiting.remove(name)
            sorted[name] = module
        }
        dependencies.projectDependencies.forEach(::visit)
        return sorted.values.toList()
    }

    private fun compileJavaLibraries(modules: List<JavaLibraryModule>, appRoot: File, build: File): Map<String, File> {
        if (modules.isEmpty()) return emptyMap()
        val javaApi = copyAsset(build, "java-api.jar")
        val libraries = linkedMapOf<String, File>()
        val snapshot = checkNotNull(appRoot.parentFile).toPath()
        for ((index, module) in modules.withIndex()) {
            val root = workspaceRoot(module.directory)
            require(root.toPath().startsWith(snapshot) && root != appRoot) { "Java 库 :${module.name} 不在所选工程快照中" }
            val sourceRoot = projectFile(root, "src")
            val javaRoot = projectFile(root, "src/main/java").toPath()
            val sources = sourceRoot.walkTopDown().onEnter { directory ->
                checkInterrupted()
                require(directory == directory.canonicalFile) { "Java 库源码目录必须在工程快照中" }
                true
            }.filter(File::isFile).onEach { file ->
                checkInterrupted()
                require(file == file.canonicalFile && file.toPath().startsWith(javaRoot) && file.extension == "java") {
                    "Java 库 :${module.name} 仅支持 src/main/java 中的 Java 源码：${file.relativeTo(root)}"
                }
            }.sorted().toList()
            val output = File(build, "java-library-$index").apply { check(mkdir()) }
            val classpath = module.projectDependencies.distinct().map(libraries::getValue) + module.mavenJars.distinct()
            if (sources.isNotEmpty()) {
                try {
                    compileJava(sources, output, javaApi, classpath)
                } catch (error: IllegalStateException) {
                    throw IllegalStateException("Java 库 :${module.name} 编译失败。\n${error.message}", error)
                }
            }
            libraries[module.name] = output
        }
        return libraries
    }

    /** The external project is already a private, size-limited snapshot. Compile it in place. */
    private fun composeSources(appRoot: File, sourceSet: String): SourceFiles {
        fun files(folder: String): List<File> {
            val root = projectFile(appRoot, "src/$sourceSet/$folder")
            if (!root.exists()) return emptyList()
            require(root.isDirectory) { "Source path is not a directory: src/$sourceSet/$folder" }
            return root.walkTopDown().onEnter { directory ->
                checkInterrupted()
                require(directory == directory.canonicalFile) { "Source folders must be inside the workspace." }
                true
            }.filter { it.extension in setOf("java", "kt") && it.isFile }.onEach { file ->
                checkInterrupted()
                require(file == file.canonicalFile) { "Source files must be inside the workspace." }
            }.sorted().toList()
        }

        val java = files("java")
        val kotlin = files("kotlin")
        return SourceFiles(java.filter { it.extension == "java" }, (kotlin + java).filter { it.extension == "kt" })
    }

    private fun runComposeTests(
        sources: SourceFiles,
        build: File,
        sdk: ComposeSdk,
        classpath: List<File>,
        dexClasspath: List<File>,
        mainClasses: List<File>,
        projectDex: List<File>,
        toolchain: KotlinToolchain,
        minSdk: Int,
    ): Result {
        val junit = listOf(copyAsset(build, "junit-api.jar"), copyAsset(build, "hamcrest-api.jar"))
        val classes = compileSourceFiles(
            sources, File(build, "test-classes"), sdk.androidJar, classpath + mainClasses + junit,
            toolchain, compose = true, friendPaths = mainClasses,
        )
        return runAndroidTests(classes, build, sdk.androidJar, dexClasspath + mainClasses + junit,
            projectDex + sdk.dependencyDex, minSdk)
    }

    private fun runAndroidTests(
        classes: List<File>, build: File, androidJar: File, dexClasspath: List<File>, runtimeDex: List<File>, minSdk: Int,
    ): Result {
        val compiledTests = classFiles(classes).toList()
        val names = compiledTests.filter { it.name.endsWith("Test") && '$' !in it.file.name }.map { it.name }.sorted()
        if (names.isEmpty()) return Result(
            "test", false, 0, 0, "No JUnit classes named *Test were found under app/src/test.", noTests = true,
        )
        require(names.size <= TestIpc.MAX_CLASSES && names.all {
            it.length <= TestIpc.MAX_CLASS_NAME && TestIpc.className.matches(it)
        }) { "Use at most ${TestIpc.MAX_CLASSES} valid JUnit test class names." }
        val dex = dexCompose(
            compiledTests.map { it.file }, dexClasspath, androidJar, minSdk, File(build, "test-dex"),
        ).single()
        require(dex.length() in 1..TestIpc.MAX_DEX_BYTES.toLong()) {
            "The compiled tests exceed the isolated runner's ${TestIpc.MAX_DEX_BYTES / 1024} KiB DEX limit."
        }
        checkInterrupted()
        return IsolatedTestClient(appContext).run(dex.readBytes(), names, runtimeDex)
    }

    private fun dexCompose(program: List<File>, classpath: List<File>, androidJar: File, minSdk: Int, output: File): List<File> {
        checkInterrupted()
        check(output.mkdir())
        val diagnostics = StringBuilder()
        val handler = object : DiagnosticsHandler {
            override fun error(diagnostic: Diagnostic) {
                if (diagnostics.length < TestIpc.MAX_OUTPUT) diagnostics.appendLine(diagnostic.diagnosticMessage)
            }
        }
        try {
            D8.run(
                D8Command.builder(handler)
                    .addProgramFiles(program.map(File::toPath))
                    .addClasspathFiles(classpath.map(File::toPath))
                    .addLibraryFiles(androidJar.toPath())
                    .setMinApiLevel(minSdk)
                    .setOutput(output.toPath(), OutputMode.DexIndexed)
                    .build(),
            )
        } catch (error: Exception) {
            throw IllegalStateException("D8 compilation failed.\n${diagnostics.ifEmpty { error.message.orEmpty() }}", error)
        }
        return dexFiles(output).also { check(it.isNotEmpty()) { "D8 did not produce DEX." } }
    }

    private fun runProject(inputs: () -> SourceSet): Result {
        var stage = "workspace"
        val output = StringBuilder()
        fun failed(message: String): Result {
            output.appendLine(message)
            return Result(stage, false, 0, 0, output.toString().trimEnd())
        }

        var buildDirectory: File? = null
        try {
            val sourceSet = inputs()
            checkInterrupted()
            stage = "compile"
            val build = Files.createTempDirectory(appContext.cacheDir.toPath(), "jvm-compiler-").toFile().canonicalFile
            buildDirectory = build
            val bootClasspath = copyAsset(build, "java-api.jar")
            val junitClasspath = copyAsset(build, "junit-api.jar")
            val hamcrestClasspath = copyAsset(build, "hamcrest-api.jar")
            val toolchain = if (sourceSet.kotlinCount > 0) KotlinToolchain(appContext) else null
            val libraries = listOf(junitClasspath, hamcrestClasspath) + listOfNotNull(toolchain?.standardLibrary())
            val mainClasses = compileSources(
                sourceSet.main, File(build, "src/main"), File(build, "main-classes"), bootClasspath, libraries, toolchain,
            )
            checkInterrupted()
            val testClasses = compileSources(
                sourceSet.tests, File(build, "src/test"), File(build, "test-classes"), bootClasspath,
                libraries + mainClasses, toolchain,
            )
            if (sourceSet.javaCount > 0) output.appendLine("ECJ compiled ${sourceSet.javaCount} Java source files on device.")
            if (sourceSet.kotlinCount > 0) output.appendLine("Kotlin/JVM compiled ${sourceSet.kotlinCount} Kotlin source files on device.")

            stage = "test"
            val compiledTests = classFiles(testClasses).take(MAX_COMPILED_CLASSES + 1).toList()
            val testNames = compiledTests.filter { it.name.endsWith("Test") && '$' !in it.file.name }
                .map { it.name }.sorted()
            if (testNames.isEmpty()) return failed("No JUnit classes named *Test were found under src/test/java or src/test/kotlin.")
            require(testNames.size <= TestIpc.MAX_CLASSES) { "Use at most ${TestIpc.MAX_CLASSES} test classes." }
            require(testNames.all { it.length <= TestIpc.MAX_CLASS_NAME && TestIpc.className.matches(it) }) {
                "A compiled test class name is invalid or too long."
            }

            stage = "dex"
            val programClasses = classFiles(mainClasses).take(MAX_COMPILED_CLASSES + 1).toList() + compiledTests
            require(programClasses.size <= MAX_COMPILED_CLASSES) { "Use at most $MAX_COMPILED_CLASSES compiled classes." }
            checkInterrupted()
            val dex = File(build, "dex").apply { mkdir() }
            val dexDiagnostics = object : DiagnosticsHandler {
                override fun error(diagnostic: Diagnostic) {
                    output.appendLine(diagnostic.diagnosticMessage.replace(build.path, "."))
                }
            }
            D8.run(
                D8Command.builder(dexDiagnostics)
                    .addProgramFiles(programClasses.map { it.file.toPath() })
                    .addLibraryFiles((libraries + bootClasspath).map { it.toPath() })
                    .setMinApiLevel(30)
                    .setOutput(dex.toPath(), OutputMode.DexIndexed)
                    .build(),
            )
            output.appendLine("D8 generated DEX on device.")
            val dexFile = File(dex, "classes.dex")
            require(dexFile.length() in 1..TestIpc.MAX_DEX_BYTES.toLong() && dex.list()?.size == 1) {
                "The compiled project exceeds the isolated runner's ${TestIpc.MAX_DEX_BYTES / 1024} KiB DEX limit."
            }

            stage = "test"
            checkInterrupted()
            val result = IsolatedTestClient(appContext).run(dexFile.readBytes(), testNames)
            return result.copy(output = output.append(result.output).toString().trimEnd())
        } catch (error: InterruptedException) {
            throw error
        } catch (error: Exception) {
            val message = error.message ?: error.javaClass.simpleName
            return failed((buildDirectory?.let { message.replace(it.path, ".") } ?: message).take(TestIpc.MAX_OUTPUT))
        } catch (error: LinkageError) {
            return failed("${error.javaClass.simpleName}: ${error.message}")
        } catch (_: StackOverflowError) {
            return failed("The project is too deeply nested for the compiler.")
        } finally {
            buildDirectory?.deleteRecursively()
        }
    }

    private fun collectSources(root: File, extension: String, budget: SourceBudget): List<SourceFile> {
        if (!root.exists()) return emptyList()
        check(root.isDirectory) { "Source path is not a directory." }
        return root.walkTopDown().onEnter { directory ->
            require(directory == directory.canonicalFile) { "Source folders must be inside the workspace." }
            require(++budget.directories <= MAX_DIRECTORIES) { "Too many source directories." }
            true
        }.filter { it.extension == extension && it.isFile }.map { file ->
            checkInterrupted()
            require(file == file.canonicalFile) { "Source files must be inside the workspace." }
            require(++budget.files <= MAX_SOURCE_FILES) { "Use at most $MAX_SOURCE_FILES source files." }
            val bytes = file.inputStream().use { stream ->
                val buffer = ByteArray(MAX_SOURCE_BYTES + 1)
                var length = 0
                while (length < buffer.size) {
                    val read = stream.read(buffer, length, buffer.size - length)
                    if (read < 0) break
                    length += read
                }
                require(length <= MAX_SOURCE_BYTES) { "A source file exceeds ${MAX_SOURCE_BYTES / 1024} KiB." }
                buffer.copyOf(length)
            }
            budget.bytes += bytes.size
            require(budget.bytes <= MAX_PROJECT_BYTES) { "Sources exceed ${MAX_PROJECT_BYTES / 1024} KiB in total." }
            SourceFile(file.relativeTo(root).path, bytes)
        }.toList().sortedBy { it.path }
    }

    private fun compileSources(
        source: Sources,
        snapshots: File,
        classes: File,
        bootClasspath: File,
        libraries: List<File>,
        toolchain: KotlinToolchain?,
    ): List<File> = compileSourceFiles(
        SourceFiles(writeSnapshots(source.java, File(snapshots, "java")), writeSnapshots(source.kotlin, File(snapshots, "kotlin"))),
        classes, bootClasspath, libraries, toolchain,
    )

    private fun compileSourceFiles(
        source: SourceFiles,
        classes: File,
        bootClasspath: File,
        libraries: List<File>,
        toolchain: KotlinToolchain?,
        compose: Boolean = false,
        friendPaths: List<File> = emptyList(),
    ): List<File> = buildList {
        if (source.kotlin.isNotEmpty()) {
            val target = File(classes, "kotlin").apply { mkdirs() }
            val diagnostics = StringBuilder()
            // K2 resolves Java source symbols. ECJ emits their class files below.
            val compiled = checkNotNull(toolchain).compile(
                source.kotlin + source.java, target, libraries + bootClasspath, compose, friendPaths,
            ) { line ->
                val remaining = TestIpc.MAX_OUTPUT - diagnostics.length
                if (remaining > 0) diagnostics.appendLine(line.take(remaining - 1))
            }
            checkInterrupted()
            check(compiled) { "Kotlin/JVM compilation failed.\n$diagnostics" }
            add(target)
        }
        if (source.java.isNotEmpty()) {
            val target = File(classes, "java").apply { mkdirs() }
            compileJava(source.java, target, bootClasspath, libraries + this)
            add(target)
        }
    }

    private fun writeSnapshots(source: List<SourceFile>, directory: File): List<File> = source.map { entry ->
        File(directory, entry.path).apply {
            parentFile?.mkdirs()
            require(!exists()) { "Duplicate source path: ${entry.path}" }
            writeBytes(entry.bytes)
        }
    }

    private fun compileJava(files: List<File>, classes: File, bootClasspath: File, libraries: List<File>) {
        val diagnostics = StringWriter()
        val options = listOf(
            "-1.8", "-proc:none", "-encoding", "UTF-8", "-maxProblems", "12",
            "-bootclasspath", bootClasspath.absolutePath,
            "-classpath", libraries.ifEmpty { listOf(classes) }.joinToString(File.pathSeparator) { it.absolutePath },
            "-d", classes.absolutePath,
        )
        val compiled = PrintWriter(diagnostics).use { writer ->
            BatchCompiler.compile((options + files.map { it.absolutePath }).toTypedArray(), writer, writer, null)
        }
        check(compiled) { "ECJ compilation failed.\n$diagnostics" }
    }

    private fun classFiles(directories: List<File>): Sequence<CompiledClass> = directories.asSequence().flatMap { directory ->
        directory.walkTopDown().filter { it.isFile && it.extension == "class" }.map { classFile ->
            val name = classFile.relativeTo(directory).path.removeSuffix(".class").replace(File.separatorChar, '.')
            CompiledClass(name, classFile)
        }
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun copyAsset(build: File, name: String): File {
        val target = File(build, name)
        appContext.assets.open("lab-compiler/$name").use { asset ->
            target.outputStream().use { asset.copyTo(it) }
        }
        return target
    }

    private fun projectFile(workspace: File, path: String): File {
        val root = workspace.canonicalFile
        val expected = File(root, path)
        require(expected.canonicalFile == expected) { "Invalid project path: $path" }
        return expected
    }

    private fun workspaceRoot(workspace: File): File {
        val root = workspace.canonicalFile
        val appData = appContext.dataDir.canonicalFile
        require(root.isDirectory && root != appData && root.toPath().startsWith(appData.toPath())) {
            "The workspace must be inside the app's private storage."
        }
        return root
    }

    private data class SourceFile(val path: String, val bytes: ByteArray)
    private data class SourceFiles(val java: List<File>, val kotlin: List<File>)
    private data class Sources(val java: List<SourceFile>, val kotlin: List<SourceFile> = emptyList())
    private data class SourceSet(val main: Sources, val tests: Sources) {
        val javaCount get() = main.java.size + tests.java.size
        val kotlinCount get() = main.kotlin.size + tests.kotlin.size
    }
    private data class CompiledClass(val name: String, val file: File)
    private class SourceBudget(var files: Int = 0, var directories: Int = 0, var bytes: Int = 0)

    private fun readProjectFile(workspace: File, path: String): String {
        val file = projectFile(workspace, path)
        require(file.isFile && file.length() in 1..4096) { "Invalid project file: $path" }
        return file.readText()
    }

    companion object {
        const val SOURCE_PATH = "src/main/java/lab/sample/Checkout.java"
        const val TEST_PATH = "src/test/java/lab/sample/CheckoutTest.java"
        private const val MAX_SOURCE_FILES = 32
        private const val MAX_SOURCE_BYTES = 32 * 1024
        private const val MAX_PROJECT_BYTES = 192 * 1024
        private const val MAX_DIRECTORIES = 96
        private const val MAX_COMPILED_CLASSES = 96

        fun acceptsSource(source: String): Boolean {
            val expression = source.removePrefix(SOURCE_PREFIX).removeSuffix(SOURCE_SUFFIX)
            return source == SOURCE_PREFIX + expression + SOURCE_SUFFIX && INTEGER_EXPRESSION.matches(expression)
        }

        private const val SOURCE_PREFIX = """package lab.sample;

public final class Checkout {
    public static int total(int subtotal, int discount) {
        return """
        private const val SOURCE_SUFFIX = """;
    }
}
"""
        private const val OPERAND = "(?:subtotal|discount|[0-9]{1,9})"
        private val INTEGER_EXPRESSION = Regex("$OPERAND(?:[ \\t]*[+*/%\\-][ \\t]*$OPERAND){0,5}")

        private const val TEST_SOURCE = """package lab.sample;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class CheckoutTest {
    @Test public void appliesDiscount() {
        assertEquals(275, Checkout.total(325, 50));
    }

    @Test public void keepsSubtotalWithoutDiscount() {
        assertEquals(325, Checkout.total(325, 0));
    }
}
"""
    }
}
