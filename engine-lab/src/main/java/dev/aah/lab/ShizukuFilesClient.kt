package dev.aah.lab

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.util.Log
import androidx.annotation.MainThread
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

enum class ShizukuFilesStatus {
    OFFLINE, UNSUPPORTED, ROOT_UNSUPPORTED, PERMISSION_REQUIRED, PERMISSION_DENIED, READY,
}

/** What the user has to do before runtime logs can be read. Empty while the service is ready. */
internal fun shizukuLogGuidance(status: ShizukuFilesStatus): String = when (status) {
    ShizukuFilesStatus.OFFLINE -> "Shizuku 服务未运行。请先在 Shizuku 中启动服务，然后重试读取目标应用日志。"
    ShizukuFilesStatus.UNSUPPORTED -> "当前 Shizuku 版本不支持用户服务。请更新 Shizuku 到 13 或更高版本后重试。"
    ShizukuFilesStatus.ROOT_UNSUPPORTED -> "Shizuku 以 root 身份运行。请改用 ADB 或无线调试启动 Shizuku 后重试。"
    ShizukuFilesStatus.PERMISSION_REQUIRED -> "AAH 尚未获得 Shizuku 授权。请在 Shizuku 的应用列表中为 AAH 授权后重试。"
    ShizukuFilesStatus.PERMISSION_DENIED -> "Shizuku 授权已被拒绝。请在 Shizuku 的已授权应用中为 AAH 开启权限后重试。"
    ShizukuFilesStatus.READY -> ""
}

/** Manual file operations against the selected package's primary emulated storage. */
class ShizukuFilesClient @MainThread constructor(context: Context) : AutoCloseable {
    private val component = ComponentName(context, ShizukuFilesService::class.java)
    private val apk = context.applicationInfo.sourceDir
    private val userId = context.applicationInfo.uid / 100_000
    private val main = Handler(Looper.getMainLooper())
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clientBinder = Binder()
    private val mutableStatus = MutableStateFlow(ShizukuFilesStatus.OFFLINE)
    val status: StateFlow<ShizukuFilesStatus> = mutableStatus.asStateFlow()
    private var active: Binding? = null
    private var activeProcess: ProcessBinding? = null
    private var compatibilityServer: IBinder? = null
    private var permissionRequest: Int? = null
    private var permissionDenied = false
    private var lastRead: ReadReceipt? = null
    private var closed = false

    private val received = Shizuku.OnBinderReceivedListener { refresh() }
    private val dead = Shizuku.OnBinderDeadListener {
        permissionRequest = null
        permissionDenied = false
        active?.connectionLost = true
        compatibilityServer = null
        disconnect()
        mutableStatus.value = ShizukuFilesStatus.OFFLINE
    }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == permissionRequest) {
            permissionRequest = null
            permissionDenied = result != PERMISSION_GRANTED
            refresh()
        }
    }

    init {
        Shizuku.addBinderReceivedListenerSticky(received, main)
        Shizuku.addBinderDeadListener(dead, main)
        Shizuku.addRequestPermissionResultListener(permissionResult, main)
        refresh()
    }

    @MainThread
    fun refresh() {
        val current = try {
            when {
                closed || !Shizuku.pingBinder() -> ShizukuFilesStatus.OFFLINE
                Shizuku.isPreV11() || Shizuku.getVersion() < 13 -> ShizukuFilesStatus.UNSUPPORTED
                Shizuku.getUid() != SHIZUKU_SHELL_UID -> ShizukuFilesStatus.ROOT_UNSUPPORTED
                Shizuku.checkSelfPermission() == PERMISSION_GRANTED -> ShizukuFilesStatus.READY
                permissionDenied || Shizuku.shouldShowRequestPermissionRationale() -> ShizukuFilesStatus.PERMISSION_DENIED
                else -> ShizukuFilesStatus.PERMISSION_REQUIRED
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Unable to query Shizuku", failure)
            ShizukuFilesStatus.OFFLINE
        }
        if (current != ShizukuFilesStatus.READY) disconnect()
        mutableStatus.value = current
    }

    @MainThread
    fun requestPermission() {
        refresh()
        if (status.value != ShizukuFilesStatus.PERMISSION_REQUIRED && status.value != ShizukuFilesStatus.PERMISSION_DENIED) return
        if (permissionRequest != null) return
        try {
            if (!Shizuku.shouldShowRequestPermissionRationale()) {
                val request = nextRequest.getAndIncrement()
                permissionRequest = request
                Shizuku.requestPermission(request)
            }
        } catch (failure: RuntimeException) {
            permissionRequest = null
            Log.w(TAG, "Unable to request Shizuku permission", failure)
            refresh()
        }
    }

    @MainThread
    fun disconnect() {
        lastRead = null
        active?.let(::release)
        activeProcess?.let(::releaseProcess)
    }

    @MainThread
    override fun close() {
        if (closed) return
        closed = true
        Shizuku.removeBinderReceivedListener(received)
        Shizuku.removeBinderDeadListener(dead)
        Shizuku.removeRequestPermissionResultListener(permissionResult)
        disconnect()
        worker.cancel()
        mutableStatus.value = ShizukuFilesStatus.OFFLINE
    }

    suspend fun list(packageName: String, relativePath: String): List<String> =
        withContext(Dispatchers.Main.immediate) {
            val target = Target(packageName, relativePath, file = false)
            lastRead = null
            checkNotNull(call(target.request(ShizukuFileAction.LIST)).getStringArray(SHIZUKU_NAMES)).toList()
        }

    suspend fun read(packageName: String, relativePath: String): String =
        withContext(Dispatchers.Main.immediate) {
            val target = Target(packageName, relativePath, file = true)
            lastRead = null
            val reply = call(target.request(ShizukuFileAction.READ))
            ReadReceipt(target, reply).also { lastRead = it }.text
        }

    suspend fun sha256(packageName: String, relativePath: String): String =
        withContext(Dispatchers.Main.immediate) {
            val target = Target(packageName, relativePath, file = true)
            lastRead = null
            checkNotNull(call(target.request(ShizukuFileAction.SHA256)).getString(SHIZUKU_READ_TEXT))
        }

    /** Reads the newest logcat records of one running package. Nothing is written to the device. */
    suspend fun logs(packageName: String, pid: Int, maxLines: Int, maxBytes: Int): ShizukuLogPage =
        withContext(Dispatchers.Main.immediate) {
            val request = ShizukuFileRequest(
                ShizukuFileAction.LOGCAT, packageName, "", pid = pid, maxLines = maxLines, maxBytes = maxBytes,
            )
            call(request).logPage()
        }

    suspend fun create(packageName: String, relativePath: String, text: String): String =
        withContext(Dispatchers.Main.immediate) {
            val target = Target(packageName, relativePath, file = true)
            ShizukuFileScope.encodeText(text)
            lastRead = null
            val request = target.request(ShizukuFileAction.CREATE).copy(content = text)
            checkNotNull(call(request).getString(SHIZUKU_READ_TEXT))
        }

    suspend fun replace(packageName: String, relativePath: String, expected: String, text: String): String =
        withContext(Dispatchers.Main.immediate) {
            val target = Target(packageName, relativePath, file = true)
            ShizukuFileScope.encodeText(text)
            val previous = lastRead?.takeIf { it.target == target && it.text == expected }
                ?: throw ShizukuFileChangedException()
            lastRead = null
            val request = target.request(ShizukuFileAction.REPLACE).copy(
                device = previous.device, inode = previous.inode, previous = expected, content = text,
            )
            val reply = call(request)
            ReadReceipt(target, reply).also { lastRead = it }.text
        }

    private data class Target(val packageName: String, val relativePath: String, val file: Boolean) {
        init {
            ShizukuFileScope.path(packageName, relativePath, file)
        }

        fun request(action: ShizukuFileAction) = ShizukuFileRequest(action, packageName, relativePath)
    }

    private class ReadReceipt(val target: Target, reply: Bundle) {
        val text = reply.getString(SHIZUKU_READ_TEXT) ?: throw IOException("Shizuku 未返回文件内容")
        val device = reply.getLong(SHIZUKU_READ_DEVICE)
        val inode = reply.getLong(SHIZUKU_READ_INODE)
    }

    private inner class Binding : ServiceConnection {
        val args = Shizuku.UserServiceArgs(component)
            .tag("files-${UUID.randomUUID()}")
            .processNameSuffix("shizuku_files")
            .daemon(false)
            .version(1)
        val ready = CompletableDeferred<IShizukuFilesService>()
        var service: IShizukuFilesService? = null
        var result: Deferred<*>? = null
        var stopped = false
        var connectionLost = false
        @Volatile var operationStarted = false

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val remote = IShizukuFilesService.Stub.asInterface(binder)
            if (active === this) {
                service = remote
                ready.complete(remote)
            } else {
                try {
                    remote.destroy()
                } catch (failure: RemoteException) {
                    Log.d(TAG, "Expired Shizuku UserService already stopped", failure)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            if (active === this) {
                connectionLost = true
                ready.completeExceptionally(IOException("Shizuku 文件服务已断开"))
                result?.cancel()
                refresh()
            }
        }
    }

    private class ProcessBinding(val runner: ShizukuFilesProcess, val result: Deferred<Bundle>) {
        var releasing = false
    }

    private suspend fun call(request: ShizukuFileRequest): Bundle {
        refresh()
        if (status.value != ShizukuFilesStatus.READY) throw IOException("Shizuku 文件访问当前不可用")
        if (active != null || activeProcess != null) throw IOException("已有文件操作正在运行")
        val serverBinder = Shizuku.getBinder() ?: throw IOException("Shizuku 已断开")
        val legacyProcessAvailable = Shizuku.getVersion() == 13
        try {
            if (compatibilityServer !== serverBinder) {
                val startupTimeout = if (legacyProcessAvailable) 5_000L else 20_000L
                callUserService(request, serverBinder, startupTimeout)?.let { return it }
                if (!legacyProcessAvailable) throw IOException("等待 Shizuku 文件服务启动超时")
                refresh()
                if (status.value != ShizukuFilesStatus.READY || Shizuku.getBinder() !== serverBinder) {
                    throw IOException("Shizuku 已断开或授权已变更")
                }
                // A missing bind callback means the failed service has not received a file operation.
                compatibilityServer = serverBinder
                Log.i(TAG, "UserService startup timed out, trying the authorized Shizuku file process")
            }
            return callProcess(request)
        } catch (failure: IllegalStateException) {
            val message = failure.message.orEmpty()
            if (message == SHIZUKU_FILE_CHANGED) throw ShizukuFileChangedException()
            if (message.startsWith(SHIZUKU_IO_ERROR)) {
                throw IOException(message.removePrefix(SHIZUKU_IO_ERROR), failure)
            }
            throw IOException("Shizuku 文件服务当前不可用", failure)
        } catch (failure: SecurityException) {
            permissionDenied = true
            throw IOException("Shizuku 授权或 ADB 身份已失效", failure)
        }
    }

    private suspend fun callUserService(
        request: ShizukuFileRequest, serverBinder: IBinder, startupTimeout: Long,
    ): Bundle? {
        val binding = Binding()
        active = binding
        try {
            Shizuku.bindUserService(binding.args, binding)
            val remote = withTimeoutOrNull(startupTimeout) { binding.ready.await() } ?: return null
            val result = worker.async {
                ensureActive()
                if (remote.authorize(clientBinder, serverBinder) != SHIZUKU_SHELL_UID) {
                    throw IOException("文件服务未以 ADB shell 身份运行")
                }
                ensureActive()
                binding.operationStarted = true
                request.execute(remote)
            }
            binding.result = result
            return withTimeoutOrNull(20_000L) { result.await() } ?: throw IOException(
                if (request.writes && binding.operationStarted) SHIZUKU_WRITE_UNCERTAIN else "Shizuku 文件操作超时",
            )
        } catch (failure: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (binding.connectionLost && request.writes && binding.operationStarted) {
                throw IOException(SHIZUKU_WRITE_UNCERTAIN, failure)
            }
            throw failure
        } catch (failure: RemoteException) {
            val message = if (request.writes && binding.operationStarted) SHIZUKU_WRITE_UNCERTAIN else "Shizuku 文件服务已断开"
            throw IOException(message, failure)
        } finally {
            if (active === binding) release(binding)
        }
    }

    private fun ShizukuFileRequest.execute(remote: IShizukuFilesService): Bundle = when (action) {
        ShizukuFileAction.LIST -> namesReply(remote.list(packageName, path))
        ShizukuFileAction.READ -> remote.read(packageName, path)
        ShizukuFileAction.SHA256 -> textReply(remote.sha256(packageName, path))
        ShizukuFileAction.CREATE -> textReply(remote.create(packageName, path, content))
        ShizukuFileAction.REPLACE -> remote.replace(packageName, path, device, inode, previous, content)
        ShizukuFileAction.LOGCAT -> remote.logs(packageName, pid, maxLines, maxBytes)
    }

    private suspend fun callProcess(request: ShizukuFileRequest): Bundle {
        val runner = ShizukuFilesProcess(apk, userId)
        val binding = ProcessBinding(runner, worker.async { runner.run(request) })
        activeProcess = binding
        try {
            val reply = withTimeoutOrNull(20_000L) { binding.result.await() }
            if (reply == null || binding.releasing) throw IOException(
                if (request.writes && runner.submitted) SHIZUKU_WRITE_UNCERTAIN else "Shizuku 兼容文件进程未完成",
            )
            Log.i(TAG, "Shizuku file process completed: ${request.action.name}")
            return reply
        } catch (failure: RemoteException) {
            val message = if (request.writes && runner.submitted) SHIZUKU_WRITE_UNCERTAIN else "Shizuku 文件进程已断开"
            throw IOException(message, failure)
        } finally {
            releaseProcess(binding)
        }
    }

    private fun releaseProcess(binding: ProcessBinding) {
        if (binding.releasing) return
        binding.releasing = true
        if (binding.result.isCompleted) {
            if (activeProcess === binding) activeProcess = null
            return
        }
        binding.runner.cancel()
        binding.result.invokeOnCompletion {
            main.post { if (activeProcess === binding) activeProcess = null }
        }
        main.postDelayed({ if (!binding.result.isCompleted) binding.runner.stop() }, 4_000L)
    }

    private fun release(binding: Binding) {
        active = null
        binding.ready.cancel()
        val result = binding.result
        if (result == null || result.isCompleted) {
            stop(binding)
            return
        }
        try {
            binding.service?.cancel()
        } catch (failure: RemoteException) {
            Log.d(TAG, "Interrupted Shizuku UserService already stopped", failure)
        }
        result.cancel()
        result.invokeOnCompletion { main.post { stop(binding) } }
        main.postDelayed({ stop(binding) }, 4_000L)
    }

    private fun stop(binding: Binding) {
        if (binding.stopped) return
        binding.stopped = true
        try {
            Shizuku.unbindUserService(binding.args, binding, true)
        } catch (failure: RuntimeException) {
            Log.d(TAG, "Unable to remove Shizuku UserService", failure)
            try {
                binding.service?.destroy()
            } catch (remoteFailure: RemoteException) {
                Log.d(TAG, "Shizuku UserService already stopped", remoteFailure)
            }
        } finally {
            try {
                Shizuku.unbindUserService(binding.args, binding, false)
            } catch (failure: RuntimeException) {
                Log.d(TAG, "Unable to detach Shizuku UserService callback", failure)
            }
        }
    }

    private companion object {
        const val TAG = "AAH.ShizukuFiles"
        val nextRequest = AtomicInteger(1)
    }
}
