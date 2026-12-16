package dev.aah.lab

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.IntentCompat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel

internal const val PROJECT_INSTALL_RESULT_ACTION = "dev.aah.lab.action.PROJECT_INSTALL_RESULT"
internal const val PROJECT_INSTALL_RESULT_SCHEME = "aah-install-result"

/** Called only through the app's explicit mutable PendingIntent handed to PackageInstaller. */
class ProjectInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PROJECT_INSTALL_RESULT_ACTION || intent.data?.scheme != PROJECT_INSTALL_RESULT_SCHEME ||
            !intent.hasExtra(PackageInstaller.EXTRA_STATUS)) return
        val token = intent.data?.schemeSpecificPart ?: return
        val session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val packageName = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        if (status == Int.MIN_VALUE) return
        ProjectInstallResults.deliver(token, session, packageName) {
            ProjectInstallEvent(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty().take(512),
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION)
                    IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) else null)
        }
    }
}

internal data class ProjectInstallEvent(val status: Int, val detail: String = "", val confirmation: Intent? = null)

internal object ProjectInstallResults {
    private val active = ConcurrentHashMap<String, Subscription>()

    class Subscription internal constructor(
        val token: String, private val sessionId: Int, private val packageName: String,
    ) : AutoCloseable {
        private val events = Channel<ProjectInstallEvent>(capacity = 2)
        private var userAction = false
        private var terminal = false

        @Synchronized
        internal fun offer(session: Int, reportedPackage: String?, event: () -> ProjectInstallEvent) {
            if (session != sessionId || reportedPackage != null && reportedPackage != packageName || terminal) return
            val result = event()
            if (result.status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                if (userAction) return
                userAction = true
            } else {
                terminal = true
            }
            events.trySend(result)
        }

        suspend fun receive() = events.receive()
        override fun close() {
            active.remove(token, this)
            events.cancel()
        }
    }

    fun subscribe(sessionId: Int, packageName: String) = Subscription(UUID.randomUUID().toString(), sessionId, packageName)
        .also { entry -> check(active.putIfAbsent(entry.token, entry) == null) }

    fun deliver(token: String, session: Int, reportedPackage: String?, event: () -> ProjectInstallEvent) {
        active[token]?.offer(session, reportedPackage, event)
    }
}

/** Track the ID and close operation as soon as the platform allocates each resource, even before a suspend returns. */
internal class ProjectInstallSessionLifetime(private val abandon: (Int) -> Unit) {
    private var id: Int? = null
    private var close: (() -> Unit)? = null
    private var settled = false

    fun created(session: Int) { check(id == null); id = session }
    fun opened(release: () -> Unit) { check(id != null && close == null); close = release }
    fun terminal() { settled = true }

    fun dispose() {
        val session = id
        id = null
        val release = close
        close = null
        runCatching { release?.invoke() }
        if (!settled && session != null) runCatching { abandon(session) }
    }
}
