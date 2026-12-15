package dev.aah.lab.compiler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.AssumptionViolatedException
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.Computer
import org.junit.runner.Description
import org.junit.runner.Request
import org.junit.runner.Runner
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunNotifier
import org.junit.runners.BlockJUnit4ClassRunner
import org.junit.runners.model.FrameworkMethod
import org.junit.runners.model.RunnerBuilder

class ProjectJUnitTest {
    // Keep synthetic failures out of Gradle's test discovery without excluding any real
    // tests. Run each unannotated fixture method using standard JUnit test semantics.
    private fun runFixtures(vararg classes: Class<*>): ProjectJUnitOutcome =
        runProjectJUnit(Request.classes(object : Computer() {
            override fun getRunner(builder: RunnerBuilder, testClass: Class<*>): Runner =
                object : BlockJUnit4ClassRunner(testClass) {
                    override fun computeTestMethods(): List<FrameworkMethod> =
                        listOf(FrameworkMethod(testClass.getMethod("fixture")))
                }
        }, *classes))

    @Test fun onlyExecutedTestsArePassingEvidence() {
        val outcome = runFixtures(Passing::class.java, MethodSkipped::class.java,
            ClassSkipped::class.java, InlineIgnored::class.java)
        assertTrue(outcome.result.wasSuccessful())
        assertEquals(1, outcome.testsRun)
        assertEquals(3, outcome.skipped)
    }

    @Test fun fullySkippedDoesNotCreatePassingEvidence() {
        val outcome = runFixtures(MethodSkipped::class.java, InlineIgnored::class.java)
        assertTrue(outcome.result.wasSuccessful())
        assertEquals(0, outcome.testsRun)
        assertEquals(2, outcome.skipped)
    }

    @Test fun regularJUnitFailureIsNotClassifiedAsSkipped() {
        val outcome = runFixtures(Failing::class.java)
        assertFalse(outcome.result.wasSuccessful())
        assertEquals(1, outcome.testsRun)
        assertEquals(1, outcome.result.failureCount)
        assertEquals(0, outcome.skipped)
    }

    @Test fun overlappingFixturesWithTheSameDescriptionAreNotCountedAsPassing() {
        val same = Description.createTestDescription("fixture", "same")
        val outcome = runProjectJUnit(Request.runner(object : Runner() {
            override fun getDescription() = same
            override fun run(notifier: RunNotifier) {
                repeat(2) { notifier.fireTestStarted(same) }
                repeat(2) { notifier.fireTestAssumptionFailed(Failure(same, AssumptionViolatedException("skip"))) }
                repeat(2) { notifier.fireTestFinished(same) }
            }
        }))
        assertTrue(outcome.result.wasSuccessful())
        assertEquals(0, outcome.testsRun)
        assertEquals(2, outcome.skipped)
    }

    class Passing { fun fixture() = Unit }
    class Failing { fun fixture() { assertTrue(false) } }
    class MethodSkipped { fun fixture() { assumeTrue(false) } }
    class InlineIgnored { @Ignore fun fixture() { assertTrue(false) } }
    class ClassSkipped {
        fun fixture() { assertTrue(false) }
        companion object { @JvmStatic @BeforeClass fun skipClass() { assumeTrue(false) } }
    }
}
