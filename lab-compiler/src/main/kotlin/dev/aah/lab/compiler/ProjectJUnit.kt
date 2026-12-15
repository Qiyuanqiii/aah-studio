package dev.aah.lab.compiler

import org.junit.runner.Description
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import org.junit.runner.Result
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunListener

internal data class ProjectJUnitOutcome(val result: Result, val testsRun: Int, val skipped: Int)

internal fun runProjectJUnit(testClasses: Array<Class<*>>): ProjectJUnitOutcome =
    runProjectJUnit(Request.classes(*testClasses))

internal fun runProjectJUnit(request: Request): ProjectJUnitOutcome {
    val runner = JUnitCore()
    // JUnit serializes callbacks for listeners without @RunListener.ThreadSafe.
    val active = mutableMapOf<Description, Int>()
    var skippedTests = 0
    var skippedAssumptions = 0
    runner.addListener(object : RunListener() {
        override fun testStarted(description: Description) {
            active[description] = (active[description] ?: 0) + 1
        }
        override fun testFinished(description: Description) {
            val remaining = (active[description] ?: 1) - 1
            if (remaining == 0) active.remove(description) else active[description] = remaining
        }
        override fun testAssumptionFailure(failure: Failure) {
            val description = failure.description
            // A class initialization assumption may skip a suite without ever increasing runCount.
            // Runner-supplied display descriptions need not be distinct. Count the
            // individual assumption events even if parallel tests share a description.
            if ((active[description] ?: 0) > 0) skippedTests++
            skippedAssumptions++
        }
    })
    val result = runner.run(request)
    // JUnit 4 includes method-level assumption failures in runCount, but excludes @Ignore.
    return ProjectJUnitOutcome(result, (result.runCount - skippedTests).coerceAtLeast(0),
        skippedAssumptions + result.ignoreCount)
}
