package dev.aah.gradleworker

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal data class ExecutedSuite(val tests: Long, val failed: Long, val skipped: Long, val reportPath: String) {
    fun matches(suite: JUnitSummary) = tests == suite.tests && failed == suite.failures + suite.errors && skipped == suite.skipped
}

/** The private job directory is new for each invocation. Never infer executed variants by listing build/test-results. */
internal fun readAggregateSuites(file: File, requested: Set<String>): Map<String, ExecutedSuite>? {
    if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return emptyMap()
    if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() > 65_536L) return null
    val found = mutableMapOf<String, ExecutedSuite>()
    val directories = mutableSetOf<String>()
    return try {
        file.bufferedReader().useLines { lines ->
            for (line in lines) {
                val fields = line.split('\t')
                if (fields.size != 5) return null
                val task = fields[0]
                if (task !in requested && !belongsToAggregate(task, requested)) return null
                val path = fields[4]
                // Relative to this fresh job's project. Two tasks writing the same directory
                // cannot be attributed independently after Gradle finishes.
                if (path.split('/').any { it.isEmpty() || it == "." || it == ".." } ||
                    path.any { it.isISOControl() } || !directories.add(path)) return null
                val counts = fields.subList(1, 4).map { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: return null }
                val (tests, failed, skipped) = counts
                if (tests == 0L || failed > tests || skipped > tests - failed) return null
                if (found.put(task, ExecutedSuite(tests, failed, skipped, path)) != null) return null
            }
        }
        found
    } catch (_: java.io.IOException) { null }
}

// Gradle variant names are not limited to ASCII. The graph witness supplies the identity;
// a reported leaf must still be exactly one non-control path component of the selected module.
private fun variantTask(name: String): Boolean =
    name.startsWith("test") && name.endsWith("UnitTest") && name.length > "testUnitTest".length &&
        name.none { it == ':' || it == '/' || it == '\\' || it.isISOControl() }

internal fun belongsToAggregate(task: String, requested: Set<String>): Boolean {
    val name = task.substringAfterLast(':')
    return task.startsWith(':') && task.substringBeforeLast(':') + ":test" in requested &&
        (name == "test" || variantTask(name))
}
