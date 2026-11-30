package dev.aah

import android.content.Context
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.CodingWorkspace
import java.nio.file.Files
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IsolatedJavaTest {
    @Test fun compilesMultipleJava8FilesAndRunsMultipleTestClasses() = withWorkspace { _, workspace ->
        workspace.writeFile("src/main/java/sample/math/Values.java", """
            package sample.math;
            import java.util.ArrayList;
            import java.util.Arrays;
            import java.util.List;
            public class Values {
                public static List<Integer> doubled() {
                    List<Integer> result = new ArrayList<>();
                    Arrays.asList(2, 3).forEach(value -> result.add(value * 2));
                    return result;
                }
            }
        """.trimIndent())
        workspace.writeFile("src/main/java/sample/math/Summary.java", """
            package sample.math;
            public class Summary {
                public static int first() { return Values.doubled().get(0); }
            }
        """.trimIndent())
        workspace.writeFile("src/test/java/sample/math/SummaryTest.java", """
            package sample.math;
            import org.junit.Test;
            import static org.junit.Assert.assertEquals;
            public class SummaryTest {
                @Test public void checksSummary() { assertEquals(4, Summary.first()); }
            }
        """.trimIndent())
        workspace.writeFile("src/test/java/sample/math/ValuesTest.java", """
            package sample.math;
            import java.util.Arrays;
            import org.junit.Test;
            import static org.hamcrest.CoreMatchers.is;
            import static org.junit.Assert.assertThat;
            public class ValuesTest {
                @Test public void checksValues() { assertThat(Values.doubled(), is(Arrays.asList(4, 6))); }
            }
        """.trimIndent())

        val output = workspace.compileTest()
        assertTrue(output, "ECJ compiled 6 Java source files on device." in output)
        assertTrue(output, "Tests run: 4, Failures: 0" in output)
    }

    @Test fun testsRunWithAnIsolatedUidAndCannotReadTheOwnersPrivateFile() = withWorkspace { context, workspace ->
        val privateFile = Files.createTempFile(context.cacheDir.toPath(), "private-sandbox-fixture-", ".txt").toFile()
        try {
            privateFile.writeText("private sandbox fixture")
            assertTrue(privateFile.canRead())
            workspace.writeFile("src/test/java/sample/IsolationTest.java", """
                package sample;
                import java.io.FileInputStream;
                import java.io.IOException;
                import org.junit.Test;
                import static org.junit.Assert.*;
                public class IsolationTest {
                    @Test public void checksOwnerBoundary() throws Exception {
                        Class<?> process = Class.forName("android.os.Process");
                        assertTrue((Boolean) process.getMethod("isIsolated").invoke(null));
                        int uid = ((Integer) process.getMethod("myUid").invoke(null)).intValue();
                        assertNotEquals(${Process.myUid()}, uid);
                        try (FileInputStream input = new FileInputStream("${privateFile.absolutePath}")) {
                            input.read();
                            fail("The isolated runner read the owner's private fixture.");
                        } catch (IOException expected) { }
                    }
                }
            """.trimIndent())

            val output = workspace.compileTest()
            assertTrue(output, "Tests run: 3, Failures: 0" in output)
        } finally {
            privateFile.delete()
        }
    }

    private fun withWorkspace(test: (Context, CodingWorkspace) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "isolated-java-test-").toFile()
        try {
            val workspace = CodingWorkspace(context, directory, seedCheckout = true) {}
            workspace.patchSource("subtotal + discount", "subtotal - discount")
            test(context, workspace)
        } finally {
            directory.deleteRecursively()
        }
    }
}
