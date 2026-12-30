package com.junctioner.timewise

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock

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

/** Wall-clock rollback invalidates the UsageEvents query cursor and inferred state. */
internal object UsageEventClockPolicy {
    fun shouldResetCursor(lastQueryTimeMillis: Long, nowMillis: Long): Boolean =
        lastQueryTimeMillis > 0L && nowMillis < lastQueryTimeMillis

    /** Events published before a monitoring gap must never re-activate a stale foreground state. */
    fun shouldIgnoreStaleEvent(eventTimeMillis: Long, ignoreBeforeMillis: Long): Boolean =
        ignoreBeforeMillis > 0L && eventTimeMillis < ignoreBeforeMillis
}

/** Diagnostic-only UsageEvents inference. No other-app UI or content is accessed. */
class UsageStatsProbe(private val context: Context) {
    private var lastQueryTime = 0L
    private var foregroundPackage: String? = null
    private var latestType = "NO_FOREGROUND_EVENT"
    private var latestTime = 0L
    private var ignoreEventsBeforeMillis = 0L
    private var handledSelfResumeTimeMillis = 0L
    private var foregroundBeforeLock: String? = null
    private var lastConfirmedForeground: String? = null
    private var lockBoundaryTimeMillis = 0L
    private var unlockConfirmationPending = false
    private var freshStart = true
    private val processStartedElapsedMs = SystemClock.elapsedRealtime()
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
        // UsageEvents timestamps use wall-clock time. If the device clock moves
        // backwards, the previous query cursor can be later than 'now', producing
        // an invalid query window and repeated sampling failures. Drop inferred
        // state and rebuild from a bounded lookback instead of reusing stale state.
        if (UsageEventClockPolicy.shouldResetCursor(lastQueryTime, now)) {
            reset()
        }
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
        var selfResumeTimeMillis: Long? = null
        val probeEvents = mutableListOf<ProbeEvent>()
        if (events != null) {
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (UsageEventClockPolicy.shouldIgnoreStaleEvent(
                        event.timeStamp, ignoreEventsBeforeMillis
                    )
                ) {
                    continue
                }
                val type = event.eventType
                val packageName = event.packageName
                eventCount++
                // Track the probe's own resume so the pause it causes on the
                // previous app can be excluded from foreground transitions.
                if (packageName == context.packageName) {
                    if (isForegroundResume(type) && event.timeStamp >= (selfResumeTimeMillis ?: 0L)) {
                        selfResumeTimeMillis = event.timeStamp
                    }
                    continue
                }
                rawPackageName = packageName
                rawType = describeEventType(type)
                rawTime = event.timeStamp
                probeEvents += ProbeEvent(
                    packageName = packageName,
                    kind = mapEventKind(type),
                    timestamp = event.timeStamp
                )

                val kind = mapEventKind(type)
                if ((kind == ProbeEventKind.ACTIVITY_RESUMED ||
                        kind == ProbeEventKind.MOVE_TO_FOREGROUND) &&
                    !packageName.isNullOrBlank()
                ) {
                    val record = ForegroundRecord(
                        packageName = packageName,
                        eventType = kind.name,
                        timestamp = event.timeStamp
                    )
                    val key = "${record.timestamp}|${record.packageName}|${record.eventType}"
                    foregroundHistory[key] = record
                }
            }
        }

        // Replayed overlap events are deduplicated and sorted so delayed
        // UsageEvents are inserted at their actual event time.
        val orderedHistory = foregroundHistory.values
            .sortedByDescending { it.timestamp }
            .take(MAX_HISTORY_RECORDS)
        foregroundHistory.clear()
        orderedHistory.forEach { record ->
            val key = "${record.timestamp}|${record.packageName}|${record.eventType}"
            foregroundHistory[key] = record
        }

        val reduced = ForegroundEventReducer.reduce(
            ForegroundState(foregroundPackage, latestType, latestTime),
            probeEvents,
            context.packageName,
            selfResumeTimeMillis
        )
        val selfResume = ForegroundBoundaryPolicy.applySelfResume(
            state = reduced,
            selfResumeTimeMillis = selfResumeTimeMillis,
            handledSelfResumeTimeMillis = handledSelfResumeTimeMillis,
            nowMillis = now
        )
        handledSelfResumeTimeMillis = selfResume.handledSelfResumeTimeMillis
        var state = selfResume.state
        if (selfResume.triggered) {
            // The user opened TimeWise: the previous app's PAUSED was suppressed
            // by the self-resume tolerance, so end its inferred foreground now
            // rather than attributing TimeWise foreground time to it.
            foregroundBeforeLock = null
            lastConfirmedForeground = null
            lockBoundaryTimeMillis = 0L
            unlockConfirmationPending = false
        } else {
            val screenOff = screenUnavailable ||
                ForegroundBoundaryPolicy.isScreenOffBoundary(state.eventType)
            if (screenOff) {
                if (foregroundBeforeLock == null) {
                    foregroundBeforeLock =
                        foregroundPackage ?: state.packageName ?: lastConfirmedForeground
                    lockBoundaryTimeMillis = now
                }
                unlockConfirmationPending = true
            } else if (unlockConfirmationPending &&
                ForegroundBoundaryPolicy.isUnlockBoundary(state.eventType)
            ) {
                unlockConfirmationPending = false
                val candidate = foregroundBeforeLock
                foregroundBeforeLock = null
                state = ForegroundBoundaryPolicy.resolveUnlockConfirmation(
                    state = state,
                    events = probeEvents,
                    candidatePackage = candidate,
                    lockBoundaryTimeMillis = lockBoundaryTimeMillis,
                    nowMillis = now
                )
                lockBoundaryTimeMillis = 0L
                if (state.packageName != null) lastConfirmedForeground = state.packageName
            } else if (state.packageName != null) {
                lastConfirmedForeground = state.packageName
                foregroundBeforeLock = null
                unlockConfirmationPending = false
            }
        }
        if (freshStart && state.packageName == null && !selfResume.triggered) {
            // elapsedRealtime starts at boot, so measure the window from this
            // probe's construction (boot receiver or process restart) to exclude
            // the pre-restart ACTIVITY_RESUMED that shutdown never emits a PAUSED for.
            val evidenceWindowMillis =
                (SystemClock.elapsedRealtime() - processStartedElapsedMs)
                    .coerceAtMost(RESTART_EVIDENCE_WINDOW_MILLIS)
            state = ForegroundBoundaryPolicy.resolveRestartConfirmation(
                state = state,
                events = probeEvents,
                ownPackageName = context.packageName,
                systemUiPackages = SystemUiPackagePolicy.DEFAULT_SYSTEM_UI_PACKAGES,
                windowStartTimeMillis = now - evidenceWindowMillis,
                nowMillis = now
            )
        }
        foregroundPackage = state.packageName
        latestType = state.eventType
        latestTime = state.eventTimeMillis
        lastQueryTime = now

        // Query even while locked/screen-off so the event cursor does not jump
        // over system events. Never expose a foreground app in that state.
        if (screenUnavailable) {
            foregroundPackage = null
            latestType = if (!power.isInteractive) "SCREEN_NON_INTERACTIVE" else "KEYGUARD_SHOWN"
            // Advance the cursor to this sample so replayed screen-off events do
            // not repeatedly clear the inferred state; unlock events are later
            // than this sample and still pass the reducer's timestamp filter.
            latestTime = now
            return ForegroundResult(
                "屏幕关闭或锁屏", null, latestType, latestTime,
                rawPackageName, rawType, rawTime, eventCount, orderedHistory
            )
        }

        freshStart = false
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

    private fun isForegroundResume(type: Int): Boolean =
        type == UsageEvents.Event.ACTIVITY_RESUMED || type == UsageEvents.Event.MOVE_TO_FOREGROUND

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

    /** Discard stale inference and replayed events from before a monitoring gap. */
    @Synchronized
    fun resetAfterGap(nowMillis: Long) {
        reset()
        lastQueryTime = nowMillis
        ignoreEventsBeforeMillis = nowMillis - EVENT_PUBLISH_TOLERANCE_MILLIS
    }

    private fun reset() {
        lastQueryTime = 0L
        foregroundPackage = null
        latestType = "NO_FOREGROUND_EVENT"
        latestTime = 0L
        ignoreEventsBeforeMillis = 0L
        handledSelfResumeTimeMillis = 0L
        foregroundBeforeLock = null
        lastConfirmedForeground = null
        lockBoundaryTimeMillis = 0L
        unlockConfirmationPending = false
        freshStart = true
        foregroundHistory.clear()
    }

    private companion object {
        const val INITIAL_LOOKBACK_MILLIS = 24L * 60L * 60L * 1000L
        const val QUERY_OVERLAP_MILLIS = 2L * 60L * 1000L
        const val MAX_HISTORY_RECORDS = 100
        /** UsageEvents publication may lag a couple of seconds behind wall clock. */
        const val EVENT_PUBLISH_TOLERANCE_MILLIS = 2_000L
        /** Upper bound for post-boot / post-restart foreground evidence. */
        const val RESTART_EVIDENCE_WINDOW_MILLIS = 60_000L
    }
}
