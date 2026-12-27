package com.junctioner.timewise

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.PowerManager

data class ForegroundRecord(
    val packageName: String,
    val eventType: String,
    val timestamp: Long
)

data class ForegroundResult(
    val status: String,
    val packageName: String?,
    val eventType: String,
    val eventTimeMillis: Long,
    val rawEventPackageName: String? = null,
    val rawEventType: String = "NO_EVENT",
    val rawEventTimeMillis: Long = 0L,
    val eventsRead: Int = 0,
    val history: List<ForegroundRecord> = emptyList()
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
    private val foregroundHistory = linkedMapOf<String, ForegroundRecord>()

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
        val probeEvents = mutableListOf<ProbeEvent>()
        if (events != null) {
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val type = event.eventType
                val kind = mapEventKind(type)
                eventCount++
                rawPackageName = event.packageName
                rawType = describeEventType(type)
                rawTime = event.timeStamp
                probeEvents += ProbeEvent(
                    packageName = event.packageName,
                    kind = kind,
                    timestamp = event.timeStamp
                )

                if ((kind == ProbeEventKind.ACTIVITY_RESUMED ||
                        kind == ProbeEventKind.MOVE_TO_FOREGROUND) &&
                    !event.packageName.isNullOrBlank()
                ) {
                    val record = ForegroundRecord(
                        packageName = event.packageName,
                        eventType = kind.name,
                        timestamp = event.timeStamp
                    )
                    val key = "${record.timestamp}|${record.packageName}|${record.eventType}"
                    foregroundHistory[key] = record
                }
            }
        }

        // Keep a bounded, deduplicated history. Sorting also handles events that
        // arrive late inside the overlapping query window.
        val orderedHistory = foregroundHistory.values
            .sortedBy { it.timestamp }
            .takeLast(MAX_HISTORY_RECORDS)
        foregroundHistory.clear()
        orderedHistory.forEach { record ->
            val key = "${record.timestamp}|${record.packageName}|${record.eventType}"
            foregroundHistory[key] = record
        }

        val reduced = ForegroundEventReducer.reduce(
            ForegroundState(foregroundPackage, latestType, latestTime),
            probeEvents
        )
        foregroundPackage = reduced.packageName
        latestType = reduced.eventType
        latestTime = reduced.eventTimeMillis
        lastQueryTime = now

        // Query even while locked/screen-off so the event cursor does not jump
        // over system events. Never expose a foreground app in that state.
        if (screenUnavailable) {
            foregroundPackage = null
            latestType = "SCREEN_NOT_INTERACTIVE"
            latestTime = now
            return ForegroundResult(
                "屏幕关闭或锁屏", null, latestType, latestTime,
                rawPackageName, rawType, rawTime, eventCount, orderedHistory
            )
        }

        return if (foregroundPackage.isNullOrBlank()) {
            ForegroundResult(
                "无法确认前台应用（UNKNOWN）", null, latestType, latestTime,
                rawPackageName, rawType, rawTime, eventCount, orderedHistory
            )
        } else {
            ForegroundResult(
                "根据最近使用事件推断", foregroundPackage, latestType, latestTime,
                rawPackageName, rawType, rawTime, eventCount, orderedHistory
            )
        }
    }

    private fun mapEventKind(type: Int): ProbeEventKind = when {
        type == UsageEvents.Event.SCREEN_INTERACTIVE -> ProbeEventKind.SCREEN_INTERACTIVE
        type == UsageEvents.Event.SCREEN_NON_INTERACTIVE -> ProbeEventKind.SCREEN_NON_INTERACTIVE
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && type == UsageEvents.Event.KEYGUARD_SHOWN -> ProbeEventKind.KEYGUARD_SHOWN
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && type == UsageEvents.Event.KEYGUARD_HIDDEN -> ProbeEventKind.KEYGUARD_HIDDEN
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && type == UsageEvents.Event.ACTIVITY_RESUMED -> ProbeEventKind.ACTIVITY_RESUMED
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && type == UsageEvents.Event.ACTIVITY_PAUSED -> ProbeEventKind.ACTIVITY_PAUSED
        type == UsageEvents.Event.MOVE_TO_FOREGROUND -> ProbeEventKind.MOVE_TO_FOREGROUND
        type == UsageEvents.Event.MOVE_TO_BACKGROUND -> ProbeEventKind.MOVE_TO_BACKGROUND
        else -> ProbeEventKind.OTHER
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
        foregroundHistory.clear()
    }

    private companion object {
        const val INITIAL_LOOKBACK_MILLIS = 24L * 60L * 60L * 1000L
        const val QUERY_OVERLAP_MILLIS = 2L * 60L * 1000L
        const val MAX_HISTORY_RECORDS = 100
    }
}
