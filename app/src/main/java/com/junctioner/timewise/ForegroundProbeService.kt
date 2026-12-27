package com.junctioner.timewise

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

class ForegroundProbeService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_CONNECTED, true)
            .putLong(KEY_EVENT_TIME, System.currentTimeMillis())
            .putString(KEY_EVENT_TYPE, "SERVICE_CONNECTED")
            .apply()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return

        // Only packageName and event metadata are read. No text or node content is accessed.
        val packageName = event.packageName?.toString().orEmpty()
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString(KEY_LAST_PACKAGE, packageName)
            .putLong(KEY_EVENT_TIME, System.currentTimeMillis())
            .putString(KEY_EVENT_TYPE, event.eventType.toString())
            .putBoolean(KEY_CONNECTED, true)
            .apply()
    }

    override fun onInterrupt() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_CONNECTED, false)
            .putLong(KEY_EVENT_TIME, System.currentTimeMillis())
            .putString(KEY_EVENT_TYPE, "SERVICE_INTERRUPTED")
            .apply()
    }

    override fun onDestroy() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_CONNECTED, false)
            .putLong(KEY_EVENT_TIME, System.currentTimeMillis())
            .putString(KEY_EVENT_TYPE, "SERVICE_DESTROYED")
            .apply()
        super.onDestroy()
    }

    companion object {
        const val PREFS = "m1_probe"
        const val KEY_CONNECTED = "connected"
        const val KEY_LAST_PACKAGE = "last_package"
        const val KEY_EVENT_TIME = "event_time"
        const val KEY_EVENT_TYPE = "event_type"
    }
}
