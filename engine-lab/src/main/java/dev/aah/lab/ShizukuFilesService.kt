package dev.aah.lab

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.system.Os
import androidx.annotation.Keep
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

// Shizuku creates this Binder in its UserService process from the application APK.
@Keep
class ShizukuFilesService(context: Context) : IShizukuFilesService.Stub() {
    private val ownerUid = context.applicationInfo.uid
    private val files = ShizukuFileStore(ownerUid / 100_000, ::checkAlive)
    private val logs = ShizukuLogReader(::checkAlive)
    private val initialized = AtomicBoolean()
    private val used = AtomicBoolean()
    private val cancelled = AtomicBoolean()
    @Volatile private var lifetime: Pair<IBinder, IBinder>? = null
    private val exitOnDeath = IBinder.DeathRecipient { exitProcess(0) }

    override fun authorize(client: IBinder, server: IBinder): Int {
        requireOwner()
        check(initialized.compareAndSet(false, true))
        client.linkToDeath(exitOnDeath, 0)
        server.linkToDeath(exitOnDeath, 0)
        lifetime = client to server
        return Os.geteuid()
    }

    override fun destroy() {
        val caller = Binder.getCallingUid()
        if (caller == ownerUid || caller == SHIZUKU_SHELL_UID || caller == 0) exitProcess(0)
    }

    override fun cancel() {
        requireOwner()
        cancelled.set(true)
    }

    override fun list(packageName: String, relativePath: String): Array<String> =
        perform { files.list(packageName, relativePath) }

    override fun read(packageName: String, relativePath: String): Bundle =
        perform { files.read(packageName, relativePath) }

    override fun sha256(packageName: String, relativePath: String): String =
        perform { files.sha256(packageName, relativePath) }

    override fun create(packageName: String, relativePath: String, content: String): String =
        perform { files.create(packageName, relativePath, content) }

    override fun replace(
        packageName: String, relativePath: String, device: Long, inode: Long, previous: String, content: String,
    ): Bundle = perform { files.replace(packageName, relativePath, device, inode, previous, content) }

    override fun logs(packageName: String, pid: Int, maxLines: Int, maxBytes: Int): Bundle =
        perform { logs.read(packageName, pid, maxLines, maxBytes) }

    private fun requireOwner() {
        if (Os.getuid() != SHIZUKU_SHELL_UID || Os.geteuid() != SHIZUKU_SHELL_UID ||
            Binder.getCallingUid() != ownerUid
        ) throw SecurityException("仅支持 ADB 模式的 Shizuku")
    }

    private fun checkAlive() {
        val (client, server) = lifetime ?: throw SecurityException("Shizuku 会话未连接")
        if (cancelled.get()) throw IOException("文件操作已取消")
        if (!client.isBinderAlive || !server.isBinderAlive) throw SecurityException("Shizuku 会话已断开")
    }

    private fun <T> perform(operation: () -> T): T {
        requireOwner()
        check(used.compareAndSet(false, true))
        return shizukuFileErrors {
            checkAlive()
            operation()
        }
    }
}
