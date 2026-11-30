package dev.aah.lab

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class GuiVerificationService : AccessibilityService() {
    internal var interruption = 0L
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance.value = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        interruption++
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        interruption++
        if (instance.value === this) instance.value = null
    }

    internal companion object {
        private val instance = MutableStateFlow<GuiVerificationService?>(null)
        val connected = instance.asStateFlow()
    }
}
