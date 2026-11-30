package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.CodingWorkspace
import dev.aah.lab.CodexProvider
import dev.aah.lab.EngineSession
import dev.aah.lab.ModelVault
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveCodexLabTest {
    @Test fun repairsPrivateFixtureOnDeviceWithDeepSeek() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveCodex") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = requireNotNull(ModelVault(app).load()) { "请在 AAH 编程助手保存模型配置" }
        require(settings.base.trimEnd('/') == "https://api.deepseek.com" && settings.model == "deepseek-flash")
        CodexProvider(settings, EngineSession.codingToolNames).use { provider ->
            provider.start()
            assertEquals("completed", checkRepairTurn(provider.endpoint, provider.token))
            assertTrue(provider.requestCount >= 2)
        }
    }
}

internal fun checkRepairTurn(endpoint: String, token: String): String = runBlocking {
    val app = InstrumentationRegistry.getInstrumentation().targetContext
    val workspace = Files.createTempDirectory(app.filesDir.toPath(), "acceptance-").toFile()
    try {
        val events = mutableListOf<String>()
        val tools = CodingWorkspace(app, workspace, seedCheckout = true) { events.add(it) }
        val source = File(workspace, "src/main/java/lab/sample/Checkout.java")
        val tests = File(workspace, "src/test/java/lab/sample/CheckoutTest.java")
        val before = source.readText()
        val suite = tests.readText()
        val result = EngineSession(app).run(endpoint, token, tools, workspace, {}, authorizeTool = { _, _ -> })
        assertEquals("completed", result.status)
        val failed = events.indexOfFirst { it.startsWith("compile_test") && it.contains("expected:<275> but was:<375>") }
        val read = events.indexOfFirst { it.startsWith("read_source") || it.startsWith("read_file") }
        val patch = events.indexOfFirst { it.startsWith("patch_source") || it.startsWith("write_file") }
        val passed = events.indexOfLast { it.startsWith("compile_test") && it.contains("Tests run: 2, Failures: 0") }
        assertTrue("应观察到测试失败、读取、修改和复测成功", failed >= 0 && read > failed && patch > read && passed > patch)
        assertTrue(source.readText() != before)
        assertEquals(suite, tests.readText())
        assertTrue(tools.compileTest().contains("Tests run: 2, Failures: 0"))
        result.status
    } finally {
        workspace.deleteRecursively()
    }
}
