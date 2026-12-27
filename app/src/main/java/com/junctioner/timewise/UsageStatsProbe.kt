package com.junctioner.timewise

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.PowerManager

data class ForegroundResult(
    val status: String,
    val packageName: String?,
    val eventType: String,
    val eventTimeMillis: Long,
    val rawEventPackageName: String? = null,
    val rawEventType: String = "NO_EVENT",
    val rawEventTimeMillis: Long = 0L,
    val eventsRead: Int = 0
) {
    companion object {
        fun unavailable(reason: String) = ForegroundResult(reason, null, "UNKNOWN", 0L)
    }
}

/** Diagnostic-only UsageEvents inference. No other-app UI or content is accessed. */
class UsageStatsProbe(private val context: Context) {
    private var lastQueryTime = 0L
    private var foregroundPackage: String? = null
    private var latestType = "NO_FOREGROUND_EVENT"
    private var latestTime = 0L

    @Synchronized
    fun readForeground(): ForegroundResult {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val allowed = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(),
            context.packageName
        ) == AppOpsManager.MODE_ALLOWED
        if (!allowed) {
            reset()
            return ForegroundResult.unavailable("未授权使用情况访问")
        }

        val now = System.currentTimeMillis()
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val screenUnavailable = !power.isInteractive || keyguard.isKeyguardLocked

        val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        // Re-read a short overlap to tolerate delayed UsageEvents publication.
        // Events are replayed chronologically so late-arriving events inside the
        // overlap can repair the inferred state instead of being permanently skipped.
        val begin = if (lastQueryTime == 0L) {
            now - INITIAL_LOOKBACK_MILLIS
        } else {
            (lastQueryTime - QUERY_OVERLAP_MILLIS).coerceAtLeast(0L)
        }
        val events = manager.queryEvents(begin, now)
        val event = UsageEvents.Event()
        var rawPackageName: String? = null
        var rawType = "NO_EVENT"
        var rawTime = 0L
        var eventCount = 0
        if (events != null) {
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val type = event.eventType
                eventCount++
                rawPackageName = event.packageName
                rawType = describeEventType(type)
                rawTime = event.timeStamp
                if (type == UsageEvents.Event.SCREEN_NON_INTERACTIVE ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && type == UsageEvents.Event.KEYGUARD_SHOWN)) {
                    foregroundPackage = null
                    latestType = if (type == UsageEvents.Event.SCREEN_NON_INTERACTIVE) "SCREEN_NON_INTERACTIVE" else "KEYGUARD_SHOWN"
                    latestTime = event.timeStamp
                    continue
                }
                if (type == UsageEvents.Event.SCREEN_INTERACTIVE ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && type == UsageEvents.Event.KEYGUARD_HIDDEN)) {
                    foregroundPackage = null
                    latestType = if (type == UsageEvents.Event.SCREEN_INTERACTIVE) "SCREEN_INTERACTIVE" else "KEYGUARD_HIDDEN"
                    latestTime = event.timeStamp
                    continue
                }

                val foregroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    type == UsageEvents.Event.ACTIVITY_RESUMED
                } else type == UsageEvents.Event.MOVE_TO_FOREGROUND
                val backgroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    type == UsageEvents.Event.ACTIVITY_PAUSED
                } else type == UsageEvents.Event.MOVE_TO_BACKGROUND

                if (foregroundType) {
                    foregroundPackage = event.packageName
                    latestType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "ACTIVITY_RESUMED" else "MOVE_TO_FOREGROUND"
                    latestTime = event.timeStamp
                } else if (backgroundType && event.packageName == foregroundPackage) {
                    foregroundPackage = null
                    latestType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "ACTIVITY_PAUSED" else "MOVE_TO_BACKGROUND"
                    latestTime = event.timeStamp
                }
            }
        }
        lastQueryTime = now

        // Query even while locked/screen-off so the event cursor does not jump
        // over system events. Never expose a foreground app in that state.
        if (screenUnavailable) {
            foregroundPackage = null
            latestType = "SCREEN_NOT_INTERACTIVE"
            latestTime = now
            return ForegroundResult(
                "屏幕关闭或锁屏", null, latestType, latestTime,
                rawPackageName, rawType, rawTime, eventCount
            )
        }

        return if (foregroundPackage.isNullOrBlank()) {
            ForegroundResult(
                "无法确认前台应用（UNKNOWN）", null, latestType, latestTime,
                rawPackageName, rawType, rawTime, eventCount
            )
        } else {
            ForegroundResult(
                "根据最近使用事件推断", foregroundPackage, latestType, latestTime,
                rawPackageName, rawType, rawTime, eventCount
            )
        }
    }

    private fun describeEventType(type: Int): String = when (type) {
        UsageEvents.Event.MOVE_TO_FOREGROUND -> "MOVE_TO_FOREGROUND"
        UsageEvents.Event.MOVE_TO_BACKGROUND -> "MOVE_TO_BACKGROUND"
        UsageEvents.Event.SCREEN_INTERACTIVE -> "SCREEN_INTERACTIVE"
        UsageEvents.Event.SCREEN_NON_INTERACTIVE -> "SCREEN_NON_INTERACTIVE"
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (type) {
                UsageEvents.Event.ACTIVITY_RESUMED -> "ACTIVITY_RESUMED"
                UsageEvents.Event.ACTIVITY_PAUSED -> "ACTIVITY_PAUSED"
                else -> "EVENT_$type"
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                when (type) {
                    UsageEvents.Event.KEYGUARD_SHOWN -> "KEYGUARD_SHOWN"
                    UsageEvents.Event.KEYGUARD_HIDDEN -> "KEYGUARD_HIDDEN"
                    else -> "EVENT_$type"
                }
            } else "EVENT_$type"
        }
    }

    private fun reset() {
        lastQueryTime = 0L
        foregroundPackage = null
        latestType = "NO_FOREGROUND_EVENT"
        latestTime = 0L
    }

    private companion object {
        const val INITIAL_LOOKBACK_MILLIS = 24L * 60L * 60L * 1000L
        const val QUERY_OVERLAP_MILLIS = 2L * 60L * 1000L
    }
}
