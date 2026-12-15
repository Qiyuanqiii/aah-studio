package dev.aah.lab.compiler

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import android.system.OsConstants.PROT_READ
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class IsolatedTestClient(private val context: Context) {
    fun run(dex: ByteArray, classes: List<String>, runtimeDex: List<File> = emptyList()): DeviceCompiler.Result {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Run isolated tests from a worker thread." }
        require(runtimeDex.size <= TestIpc.MAX_RUNTIME_DEX_FILES &&
            runtimeDex.sumOf(File::length) <= TestIpc.MAX_RUNTIME_DEX_BYTES) {
            "The isolated runner's runtime DEX capacity was exceeded."
        }
        val runtime = ArrayList<SharedMemory>(runtimeDex.size)
        try {
            for (file in runtimeDex) {
                val memory = SharedMemory.create(file.name, file.length().toInt())
                runtime.add(memory)
                val data = memory.mapReadWrite()
                try {
                    FileInputStream(file).channel.use { stream ->
                        while (data.hasRemaining()) check(stream.read(data) > 0) { "Incomplete DEX file: ${file.name}" }
                    }
                } finally {
                    SharedMemory.unmap(data)
                }
                check(memory.setProtect(PROT_READ)) { "Could not protect the isolated runner's DEX." }
            }
            return runIsolated(dex, classes, runtime)
        } finally {
            synchronized(runtime) { runtime.forEach { it.close() } }
        }
    }

    private fun runIsolated(dex: ByteArray, classes: List<String>, runtime: ArrayList<SharedMemory>): DeviceCompiler.Result {
        val result = AtomicReference<DeviceCompiler.Result?>()
        val service = AtomicReference<Messenger?>()
        val finished = CountDownLatch(1)
        fun complete(value: DeviceCompiler.Result) {
            if (result.compareAndSet(null, value)) finished.countDown()
        }
        val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (message.what == TestIpc.RESULT && message.sendingUid >= 0 && message.sendingUid != Process.myUid()) {
                val data = message.data
                val count = data.getInt(TestIpc.COUNT)
                val failures = data.getInt(TestIpc.FAILURES)
                complete(
                    DeviceCompiler.Result(
                        "test", data.getBoolean(TestIpc.PASSED) && count > 0 && failures == 0,
                        count, failures, data.getString(TestIpc.OUTPUT).orEmpty().take(TestIpc.MAX_OUTPUT),
                        noTests = data.getBoolean(TestIpc.NO_TESTS) && count == 0 && failures == 0,
                    ),
                )
            }
            true
        })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                val remote = Messenger(binder)
                service.set(remote)
                synchronized(runtime) {
                    if (result.get() != null) return
                    val message = Message.obtain(null, TestIpc.RUN).apply {
                        replyTo = reply
                        data = Bundle().apply {
                            putByteArray(TestIpc.DEX, dex)
                            putStringArray(TestIpc.CLASSES, classes.toTypedArray())
                            putParcelableArrayList(TestIpc.RUNTIME_DEX, runtime)
                        }
                    }
                    try {
                        remote.send(message)
                    } catch (_: RemoteException) {
                        complete(failed("Could not send the test project to the isolated runner."))
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName) = complete(failed("The isolated runner exited."))
            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
            override fun onNullBinding(name: ComponentName) = complete(failed("The isolated runner did not bind."))
        }

        val intent = Intent(context, IsolatedTestService::class.java)
        val instance = "java_" + UUID.randomUUID().toString().replace("-", "")
        val bound = context.bindIsolatedService(intent, Context.BIND_AUTO_CREATE, instance, context.mainExecutor, connection)
        if (!bound) return failed("Could not bind the isolated runner.")
        try {
            if (!finished.await(TestIpc.TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                complete(failed("Isolated JUnit timed out after ${TestIpc.TIMEOUT_MS / 1_000L} seconds."))
            }
            return checkNotNull(result.get())
        } finally {
            complete(failed("Isolated JUnit was cancelled."))
            try {
                service.get()?.send(Message.obtain(null, TestIpc.STOP))
            } catch (_: RemoteException) {
                // The runner has already exited.
            } finally {
                context.unbindService(connection)
            }
        }
    }

    private fun failed(output: String) = DeviceCompiler.Result("test", false, 0, 0, output)
}
