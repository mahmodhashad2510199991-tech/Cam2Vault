package com.example.cam2vault.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Receives the hardware volume keys system-wide (other apps in front, screen off) and forwards them
 * to the recording service while the "volume-button control" switch is ON.
 * When the switch is OFF the keys are left alone, so the volume works normally.
 *
 * This service never reads the screen: it is only used to get the key events.
 */
class VolumeKeyAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not used: the service only listens to key events.
    }

    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val key = event.keyCode
        if (key != KeyEvent.KEYCODE_VOLUME_UP && key != KeyEvent.KEYCODE_VOLUME_DOWN) return false

        val service = VideoRecordingService.current
        if (service == null || !service.armed.value) return false

        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            service.handleVolumeKey()
        }
        return true // consume both DOWN and UP so the system volume does not change
    }

    companion object {
        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, VolumeKeyAccessibilityService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { token ->
                ComponentName.unflattenFromString(token) == expected
            }
        }
    }
}
