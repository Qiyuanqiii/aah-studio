package dev.aah.lab.compiler

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import javax.tools.ToolProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompiledJUnitTargetsTest {
    @Test fun launchesConcreteInheritedTestsAndIntentionalAbstractSuitesButNotAbstractFixtures() {
        val root = Files.createTempDirectory("junit-targets").toFile()
        try {
            val sources = mapOf(
                "BaseTest" to "public abstract class BaseTest { @org.junit.Test public void inherited(){ org.junit.Assert.assertEquals(2, value()); } abstract int value(); }",
                "AssertsTest" to "public abstract class AssertsTest extends org.junit.Assert {}",
                "SettingsMockTest" to "public abstract class SettingsMockTest extends java.util.Properties {}",
                "ExplicitBaseTest" to "@org.junit.runner.RunWith(org.junit.runners.JUnit4.class) public abstract class ExplicitBaseTest extends BaseTest {}",
                "BlockBaseTest" to "@org.junit.runner.RunWith(org.junit.runners.BlockJUnit4ClassRunner.class) public abstract class BlockBaseTest extends BaseTest {}",
                "ParamBaseTest" to """@org.junit.runner.RunWith(org.junit.runners.Parameterized.class)
                    public abstract class ParamBaseTest extends BaseTest {
                        @org.junit.runners.Parameterized.Parameters public static Object[] data(){return new Object[]{2};}
                        @org.junit.runners.Parameterized.Parameter public int number;
                    }""",
                "ParamChildTest" to "public class ParamChildTest extends ParamBaseTest {int value(){return number;}}",
                "Factory" to """public class Factory extends org.junit.runners.parameterized.BlockJUnit4ClassRunnerWithParametersFactory {
                    public org.junit.runner.Runner createRunnerForTestWithParameters(org.junit.runners.parameterized.TestWithParameters t)
                    throws org.junit.runners.model.InitializationError {return new org.junit.runners.BlockJUnit4ClassRunner(ChildTest.class);} }""",
                "CustomFactoryBase" to "@org.junit.runners.Parameterized.UseParametersRunnerFactory(Factory.class) public abstract class CustomFactoryBase extends ParamBaseTest {}",
                "FactorySuiteTest" to "public abstract class FactorySuiteTest extends CustomFactoryBase {}",
                "StandardChildTest" to "public class StandardChildTest extends ExplicitBaseTest {int value(){return 2;}}",
                "IgnoredBaseTest" to "@org.junit.Ignore public abstract class IgnoredBaseTest extends BaseTest {}",
                "ChildTest" to "public class ChildTest extends BaseTest { int value(){return 2;} }",
                "BrokenTest" to "public class BrokenTest extends BaseTest { int value(){return 1;} }",
                "AbstractSuiteTest" to "@org.junit.runner.RunWith(org.junit.runners.Suite.class) @org.junit.runners.Suite.SuiteClasses({ChildTest.class}) public abstract class AbstractSuiteTest {}",
                "InheritedSuiteTest" to "public abstract class InheritedSuiteTest extends AbstractSuiteTest {}",
                "LegacyTest" to "public abstract class LegacyTest { public static junit.framework.Test suite(){ return new junit.framework.JUnit4TestAdapter(ChildTest.class); }}",
                "Helper" to "public class Helper { public static class InnerTest {} }",
            ).map { (name, source) -> root.resolve("$name.java").apply { writeText("package fixture; $source") } }
            val junit = File(checkNotNull(Test::class.java.protectionDomain?.codeSource).location.toURI()).path
            val out = root.resolve("compiled").apply { mkdir() }
            assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "8", "-classpath", junit, "-d", out.path, *sources.map(File::getPath).toTypedArray()))
            val compiled = out.walkTopDown().filter { it.extension == "class" }.map {
                CompiledClass(it.relativeTo(out).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.'), it)
            }.toList()
            val boot = root.resolve("boot")
            var platformClass: Class<*>? = java.util.Properties::class.java
            while (platformClass != null) {
                val path = platformClass.name.replace('.', '/') + ".class"
                val dest = boot.resolve(path)
                checkNotNull(dest.parentFile).mkdirs()
                checkNotNull(platformClass.getResourceAsStream("/$path")).use { dest.writeBytes(it.readBytes()) }
                platformClass = platformClass.superclass
            }
            val targets = compiledJUnitTargets(compiled, listOf(File(junit), boot))
            assertEquals(listOf("fixture.AbstractSuiteTest", "fixture.BrokenTest", "fixture.ChildTest",
                "fixture.FactorySuiteTest", "fixture.IgnoredBaseTest", "fixture.InheritedSuiteTest", "fixture.LegacyTest",
                "fixture.ParamChildTest", "fixture.StandardChildTest"), targets)
            assertTrue(compiled.any { it.name == "fixture.BaseTest" })
            URLClassLoader(arrayOf(out.toURI().toURL()), javaClass.classLoader).use { loader ->
                for (name in targets) {
                    val outcome = runProjectJUnit(arrayOf(loader.loadClass(name)))
                    if (name.endsWith("IgnoredBaseTest")) {
                        assertEquals(1, outcome.skipped)
                        assertEquals(0, outcome.testsRun)
                        continue
                    }
                    assertEquals(name, 1, outcome.testsRun)
                    if (name.endsWith("BrokenTest")) assertFalse(outcome.result.wasSuccessful())
                    else assertTrue(name, outcome.result.wasSuccessful())
                }
            }
        } finally { root.deleteRecursively() }
    }
}
