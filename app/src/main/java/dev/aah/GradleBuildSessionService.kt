package dev.aah

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

// The visible Gradle worker's binding gives the AAH process its build-time priority.
class GradleBuildSessionService : Service() {
    override fun onBind(intent: Intent): IBinder = Binder()
}
