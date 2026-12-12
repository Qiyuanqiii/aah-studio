package dev.aah.gradleworker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log

class GradleJobService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeId: String? = null
    private var hostConnection: ServiceConnection? = null

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val id = requireJobId(intent.getStringExtra("jobId"))
        val project = requireNotNull(intent.data).also { require(isProjectArchive(it)) }
        val jobs = GradleJobs.of(this)
        val job = jobs.status(id)
        try {
            startForeground(NOTIFICATION_ID, notification(job?.request?.projectName.orEmpty()))
        } catch (failure: RuntimeException) {
            jobs.launchFailed(id, failure.message ?: "无法启动 Gradle 构建服务")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (job?.state == JobState.RUNNING) bindBuildHost()
        if (jobs.start(id, project) { mainHandler.post { finishStart(startId) } }) {
            activeId = id
        } else {
            finishStart(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        activeId?.let { GradleJobs.of(this).interrupt(it) }
        releaseBuildHost()
        super.onDestroy()
    }

    private fun bindBuildHost() {
        if (hostConnection != null ||
            packageManager.checkSignatures(AAH_PACKAGE, packageName) != PackageManager.SIGNATURE_MATCH
        ) return
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) = Unit
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        hostConnection = connection
        val intent = Intent().setClassName(AAH_PACKAGE, "$AAH_PACKAGE.GradleBuildSessionService")
        try {
            if (!bindService(intent, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)) releaseBuildHost()
        } catch (failure: SecurityException) {
            releaseBuildHost()
            Log.w(TAG, "无法连接 AAH 构建会话", failure)
        }
    }

    private fun finishStart(startId: Int) {
        if (stopSelfResult(startId)) releaseBuildHost()
    }

    private fun releaseBuildHost() {
        val connection = hostConnection ?: return
        hostConnection = null
        try {
            unbindService(connection)
        } catch (_: IllegalArgumentException) {
            // A failed bind may not have registered the connection.
        }
    }

    private fun notification(projectName: String): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Gradle 构建", NotificationManager.IMPORTANCE_LOW),
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("AAH 正在运行 Gradle")
            .setContentText(projectName)
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val CHANNEL_ID = "gradle-builds"
        const val NOTIFICATION_ID = 1
        const val TAG = "AAHGradleWorker"
    }
}
