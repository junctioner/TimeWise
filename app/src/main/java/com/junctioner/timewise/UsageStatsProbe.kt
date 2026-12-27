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
    val eventTimeMillis: Long
) {
    companion object {
        fun unavailable(reason: String) = ForegroundResult(reason, null, "UNKNOWN", 0L)
    }
}

/** Diagnostic-only UsageEvents inference. No other-app UI or content is accessed. */
class UsageStatsProbe(private val context: Context) {
    fun readForeground(): ForegroundResult {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val allowed = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(),
            context.packageName
        ) == AppOpsManager.MODE_ALLOWED
        if (!allowed) return ForegroundResult.unavailable("未授权使用情况访问")

        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!power.isInteractive || keyguard.isKeyguardLocked) {
            return ForegroundResult("屏幕关闭或锁屏", null, "SCREEN_NOT_INTERACTIVE", System.currentTimeMillis())
        }

        val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val end = System.currentTimeMillis()
        val begin = end - 24L * 60L * 60L * 1000L
        val events = manager.queryEvents(begin, end)
            ?: return ForegroundResult.unavailable("系统未返回使用事件")
        val event = UsageEvents.Event()
        var foregroundPackage: String? = null
        var latestType = "NO_FOREGROUND_EVENT"
        var latestTime = 0L

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val type = event.eventType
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

        return if (foregroundPackage.isNullOrBlank()) {
            ForegroundResult("无法确认前台应用（UNKNOWN）", null, latestType, latestTime)
        } else {
            ForegroundResult("根据最近使用事件推断", foregroundPackage, latestType, latestTime)
        }
    }
}
