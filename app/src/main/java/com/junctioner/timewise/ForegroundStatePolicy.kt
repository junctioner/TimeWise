package com.junctioner.timewise

/**
 * Converts the probe's retained foreground inference into a sample-safe state.
 *
 * UsageEvents timestamps identify transitions, not lease expirations: an app
 * can remain resumed for hours without another ACTIVITY_RESUMED event. When a
 * retained transition is old, preserve its inferred package but anchor the
 * first observation in this monitoring process to the current sample time so
 * an unobserved interval is never backfilled.
 */
internal object ForegroundStatePolicy {
    const val STALE_TRANSITION_TOLERANCE_MILLIS = 120_000L

    fun resolve(
        packageName: String?,
        eventType: String,
        eventTimeMillis: Long,
        nowMillis: Long,
        permissionWasLost: Boolean
    ): ForegroundState {
        if (permissionWasLost || packageName.isNullOrBlank() || eventTimeMillis <= 0L) {
            return ForegroundState(null, "NO_FOREGROUND_EVENT", nowMillis)
        }

        val effectiveTime = when {
            eventTimeMillis > nowMillis -> nowMillis
            nowMillis - eventTimeMillis > STALE_TRANSITION_TOLERANCE_MILLIS -> nowMillis
            else -> eventTimeMillis
        }
        return ForegroundState(packageName, eventType, effectiveTime)
    }
}
