package dev.aah.lab.compiler

import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Fingerprint the frozen, post-Copy snapshot. Neither previous test outcomes nor archive stamps are inputs. */
internal object CompilationFingerprint {
    fun main(
        scope: String,
        app: File,
        generated: List<File>,
        dependencies: ComposeBuildDependencies,
        sdk: ComposeSdk,
        kotlinRevision: String,
        abi: String,
        minSdk: Int,
        javaApi: File?,
    ): String = Inputs().apply {
        value("main-v1:K2-compose-jvm1.8-no-jdk-no-stdlib-no-reflect:ecj4.6.1-1.8-proc-none-utf8:d8-8.13.17-indexed")
        value(scope)
        value(abi)
        value(kotlinRevision)
        value(sdk.revision)
        value(minSdk.toString())
        val snapshot = checkNotNull(app.parentFile)
        value(app.name)
        // The linker always consumes res/ and assets/. The compiler sees the resulting R.java
        // files and any sources already copied into the Java/Kotlin source roots by preBuild.
        tree(snapshot, excluding = setOf(File(app, "src/test"), File(app, "src/main/res"), File(app, "src/main/assets")))
        files(generated)
        files(listOfNotNull(javaApi))
        files(listOf(sdk.androidJar) + sdk.classpath)
        modules(dependencies.projectDependencies, dependencies.mavenJars, dependencies.runtimeOnlyJars)
        for (module in dependencies.javaLibraries) {
            value(module.name)
            value(module.directory.relativeTo(snapshot).invariantSeparatorsPath)
            modules(module.projectDependencies, module.mavenJars, module.runtimeOnlyJars)
        }
    }.finish()

    fun test(mainKey: String, app: File, junit: List<File>): String = Inputs().apply {
        value("test-v1:friend-main")
        value(mainKey)
        tree(File(app, "src/test"))
        files(junit)
    }.finish()

    // Length delimit every item, including paths and group sizes. Only snapshot traversal is sorted.
    private class Inputs {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val size = ByteBuffer.allocate(Long.SIZE_BYTES)
        private val buffer = ByteArray(64 * 1024)
        private val inputIndices = mutableMapOf<File, Long>()

        private fun number(value: Long) {
            digest.update(size.putLong(0, value).array())
        }

        fun value(value: String) {
            val bytes = value.toByteArray()
            number(bytes.size.toLong())
            digest.update(bytes)
        }

        fun tree(root: File, excluding: Set<File> = emptySet()) {
            val entries = root.walkTopDown().onEnter {
                checkCompilationInterrupted()
                require(it == it.canonicalFile) { "Invalid compilation snapshot directory." }
                it !in excluding
            }.onFail { _, failure -> throw failure }.filter(File::isFile).sorted().toList()
            number(entries.size.toLong())
            for (entry in entries) {
                require(entry == entry.canonicalFile) { "Invalid compilation snapshot file." }
                file(entry.relativeTo(root).invariantSeparatorsPath, entry)
            }
        }

        fun modules(projects: List<String>, compile: List<File>, runtime: List<File>) {
            number(projects.size.toLong())
            projects.forEach(::value)
            files(compile)
            files(runtime)
        }

        fun files(files: List<File>) {
            number(files.size.toLong())
            for (entry in files) {
                // A transitive JAR can occur in many module classpaths. Preserve each ordered
                // reference while reading its bytes once per fingerprint, never across builds.
                val index = inputIndices[entry]
                number(index ?: -1L)
                if (index == null) {
                    inputIndices[entry] = inputIndices.size.toLong()
                    file(entry.name, entry)
                }
            }
        }

        private fun file(path: String, file: File) {
            checkCompilationInterrupted()
            value(path)
            val length = file.length()
            number(length)
            file.inputStream().use { input ->
                var total = 0L
                while (true) {
                    checkCompilationInterrupted()
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                    total += count
                }
                check(total == length) { "Compilation input changed during fingerprinting." }
            }
        }

        fun finish(): String = digest.digest().toHexString()
    }
}

internal fun checkCompilationInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException()
}
