package dev.aah.lab.compiler

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import dalvik.system.InMemoryDexClassLoader
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import junit.runner.Version

internal object TestIpc {
    const val RUN = 1
    const val STOP = 2
    const val RESULT = 3
    const val DEX = "dex"
    const val RUNTIME_DEX = "runtime-dex"
    const val CLASSES = "classes"
    const val OUTPUT = "output"
    const val COUNT = "count"
    const val FAILURES = "failures"
    const val PASSED = "passed"
    const val NO_TESTS = "no-tests"
    const val MAX_DEX_BYTES = 256 * 1024
    const val MAX_RUNTIME_DEX_FILES = 16
    const val MAX_RUNTIME_DEX_BYTES = 24L * 1024 * 1024
    const val MAX_OUTPUT = 8 * 1024
    const val MAX_CLASSES = 16
    const val MAX_CLASS_NAME = 190
    const val TIMEOUT_MS = 15_000L
    val className = Regex("[\\p{L}_$][\\p{L}\\p{N}_$]*(\\.[\\p{L}_$][\\p{L}\\p{N}_$]*)*")
}

class IsolatedTestService : Service() {
    private var started = false
    private val controller = Handler(Looper.getMainLooper()) { message ->
        when (message.what) {
            TestIpc.STOP -> endProcess()
            TestIpc.RUN -> startTests(message)
        }
        true
    }

    override fun onBind(intent: Intent): IBinder? = if (Process.isIsolated()) Messenger(controller).binder else null

    override fun onUnbind(intent: Intent): Boolean {
        endProcess()
        return false
    }

    private fun startTests(message: Message) {
        val reply = message.replyTo ?: return
        if (started) return
        started = true
        val data = message.data
        data.classLoader = SharedMemory::class.java.classLoader
        val dex = data.getByteArray(TestIpc.DEX)
        val classes = data.getStringArray(TestIpc.CLASSES)
        @Suppress("DEPRECATION")
        val runtime = data.getParcelableArrayList<SharedMemory>(TestIpc.RUNTIME_DEX).orEmpty()
        if (dex == null || dex.size !in 1..TestIpc.MAX_DEX_BYTES || classes == null ||
            classes.size !in 1..TestIpc.MAX_CLASSES ||
            classes.any { it.length > TestIpc.MAX_CLASS_NAME || !TestIpc.className.matches(it) } ||
            runtime.size > TestIpc.MAX_RUNTIME_DEX_FILES || runtime.sumOf { it.size.toLong() } > TestIpc.MAX_RUNTIME_DEX_BYTES
        ) {
            runtime.forEach { it.close() }
            sendResult(reply, false, 0, 0, "Invalid isolated test request.")
            return
        }

        // Runs even if test code blocks the main thread or leaves background work behind.
        thread(name = "java-test-watchdog", isDaemon = true) {
            Thread.sleep(TestIpc.TIMEOUT_MS + 2_000L)
            endProcess()
        }
        thread(name = "isolated-java-tests") {
            val runtimeBuffers = ArrayList<ByteBuffer>(runtime.size)
            try {
                for (entry in runtime) runtimeBuffers.add(entry.mapReadOnly())
                runTests(reply, (listOf(ByteBuffer.wrap(dex)) + runtimeBuffers).toTypedArray(), classes)
            } catch (failure: Throwable) {
                sendResult(reply, false, 0, 0, "JUnit runner failed: ${failure.javaClass.simpleName}: ${failure.message.orEmpty()}")
            } finally {
                runtimeBuffers.forEach { SharedMemory.unmap(it) }
                runtime.forEach { it.close() }
            }
        }
    }

    private fun runTests(reply: Messenger, dex: Array<ByteBuffer>, classes: Array<String>) {
        val serviceLoader = requireNotNull(javaClass.classLoader)
        val testLibraries = object : ClassLoader(serviceLoader.parent) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name.startsWith("org.junit.") || name.startsWith("junit.") || name.startsWith("org.hamcrest.") ||
                    name.startsWith("kotlin.")
                ) {
                    return serviceLoader.loadClass(name)
                }
                return super.loadClass(name, resolve)
            }
        }
        val loader = InMemoryDexClassLoader(dex, testLibraries)
        Thread.currentThread().contextClassLoader = loader
        val testClasses = classes.map { loader.loadClass(it).also { type -> check(type.classLoader === loader) } }
        val outcome = runProjectJUnit(testClasses.toTypedArray())
        val junit = outcome.result
        val output = buildString {
            appendLine("JUnit ${Version.id()} (isolated Android process)")
            appendLine("Tests run: ${outcome.testsRun}, Failures: ${junit.failureCount}")
            if (outcome.skipped > 0) appendLine("Tests skipped: ${outcome.skipped}")
            for (failure in junit.failures) {
                if (length >= TestIpc.MAX_OUTPUT) break
                appendLine("${failure.testHeader.take(512)}: ${failure.message.orEmpty().take(1024)}")
            }
        }
        sendResult(reply, junit.wasSuccessful() && outcome.testsRun > 0, outcome.testsRun, junit.failureCount, output,
            noTests = junit.wasSuccessful() && outcome.testsRun == 0)
    }

    private fun sendResult(reply: Messenger, passed: Boolean, count: Int, failures: Int, output: String, noTests: Boolean = false) {
        val message = Message.obtain(null, TestIpc.RESULT).apply {
            data = Bundle().apply {
                putBoolean(TestIpc.PASSED, passed)
                putBoolean(TestIpc.NO_TESTS, noTests)
                putInt(TestIpc.COUNT, count)
                putInt(TestIpc.FAILURES, failures)
                putString(TestIpc.OUTPUT, output.take(TestIpc.MAX_OUTPUT).trimEnd())
            }
        }
        try {
            reply.send(message)
        } catch (_: RemoteException) {
            endProcess()
        }
    }

    private fun endProcess() {
        if (Process.isIsolated()) Process.killProcess(Process.myPid())
    }
}
