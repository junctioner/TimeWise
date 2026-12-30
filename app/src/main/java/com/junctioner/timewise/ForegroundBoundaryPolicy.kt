package com.junctioner.timewise

/**
 * Pure boundary rules for two foreground-inference gaps found in device testing:
 *
 * 1. Opening TimeWise itself emits a self RESUMED event while the previous
 *    app's PAUSED is ignored by the self-resume tolerance. Without an explicit
 *    boundary, the retained third-party package keeps accumulating time even
 *    though the user has switched to TimeWise (PRD 2.2).
 * 2. Unlocking may emit KEYGUARD_HIDDEN / SCREEN_INTERACTIVE without a fresh
 *    ACTIVITY_RESUMED for the resumed third-party app. When the event stream
 *    proves that the pre-lock app neither paused nor yielded to another app,
 *    the foreground can be re-confirmed from the unlock sample onward without
 *    backfilling the locked interval (PRD 6.3).
 * 3. After a process restart or device boot, UsageEvents can prove the last
 *    resumed third-party app is still active. Re-confirm it from the current
 *    sample onward without backfilling unavailable time (PRD 8.1, 8.10).
 */
internal object ForegroundBoundaryPolicy {
    const val SELF_FOREGROUND_EVENT = "SELF_FOREGROUND"
    const val UNLOCK_CONFIRMED_EVENT = "UNLOCK_CONFIRMED"
    const val RESTART_CONFIRMED_EVENT = "RESTART_CONFIRMED"

    fun applySelfResume(
        state: ForegroundState,
        selfResumeTimeMillis: Long?,
        handledSelfResumeTimeMillis: Long,
        nowMillis: Long
    ): SelfResumeOutcome {
        val resume = selfResumeTimeMillis ?: return SelfResumeOutcome(state, handledSelfResumeTimeMillis, false)
        if (resume <= handledSelfResumeTimeMillis) {
            return SelfResumeOutcome(state, handledSelfResumeTimeMillis, false)
        }
        return SelfResumeOutcome(
            state = ForegroundState(null, SELF_FOREGROUND_EVENT, nowMillis),
            handledSelfResumeTimeMillis = resume,
            triggered = true
        )
    }

    fun isScreenOffBoundary(eventType: String): Boolean =
        eventType == "SCREEN_NON_INTERACTIVE" || eventType == "KEYGUARD_SHOWN"

    fun isUnlockBoundary(eventType: String): Boolean =
        eventType == "KEYGUARD_HIDDEN" || eventType == "SCREEN_INTERACTIVE"

    fun resolveUnlockConfirmation(
        state: ForegroundState,
        events: List<ProbeEvent>,
        candidatePackage: String?,
        lockBoundaryTimeMillis: Long,
        nowMillis: Long
    ): ForegroundState {
        val candidate = candidatePackage?.takeUnless { it.isBlank() } ?: return state
        if (state.packageName != null || !isUnlockBoundary(state.eventType)) return state
        // Require negative evidence from the event stream: no pause/background
        // for the pre-lock app and no other app resuming since the lock boundary.
        val contradictory = events.any { event ->
            event.timestamp > lockBoundaryTimeMillis && when (event.kind) {
                ProbeEventKind.ACTIVITY_PAUSED,
                ProbeEventKind.MOVE_TO_BACKGROUND -> event.packageName == candidate
                ProbeEventKind.ACTIVITY_RESUMED,
                ProbeEventKind.MOVE_TO_FOREGROUND ->
                    !event.packageName.isNullOrBlank() && event.packageName != candidate
                else -> false
            }
        }
        if (contradictory) return state
        return ForegroundState(candidate, UNLOCK_CONFIRMED_EVENT, nowMillis)
    }

    /**
     * After a process restart / boot, UsageEvents inside the post-start evidence
     * window can prove the last resumed third-party app was never paused and no
     * other app took over. Re-confirm that app from the current sample only;
     * interrupted time is never backfilled (PRD 8.1, 8.10, 6.3). Events older
     * than the window are ignored so a resume from before a shutdown or process
     * restart is never carried over, and a screen-off or keyguard-shown boundary
     * clears the candidate.
     */
    fun resolveRestartConfirmation(
        state: ForegroundState,
        events: List<ProbeEvent>,
        ownPackageName: String?,
        systemUiPackages: Set<String>,
        windowStartTimeMillis: Long,
        nowMillis: Long
    ): ForegroundState {
        if (state.packageName != null) return state
        var candidate: String? = null
        for (event in events.sortedBy { it.timestamp }) {
            if (event.timestamp < windowStartTimeMillis) continue
            val packageName = event.packageName
            when (event.kind) {
                ProbeEventKind.ACTIVITY_RESUMED,
                ProbeEventKind.MOVE_TO_FOREGROUND -> {
                    if (packageName.isNullOrBlank() ||
                        packageName == ownPackageName ||
                        packageName in systemUiPackages
                    ) {
                        candidate = null
                    } else {
                        candidate = packageName
                    }
                }
                ProbeEventKind.ACTIVITY_PAUSED,
                ProbeEventKind.MOVE_TO_BACKGROUND -> {
                    if (packageName == candidate) candidate = null
                }
                ProbeEventKind.SCREEN_NON_INTERACTIVE,
                ProbeEventKind.KEYGUARD_SHOWN -> candidate = null
                else -> Unit
            }
        }
        val confirmed = candidate ?: return state
        return ForegroundState(confirmed, RESTART_CONFIRMED_EVENT, nowMillis)
    }
}

internal data class SelfResumeOutcome(
    val state: ForegroundState,
    val handledSelfResumeTimeMillis: Long,
    val triggered: Boolean
)
