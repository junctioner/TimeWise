package com.junctioner.timewise

/**
 * Converts the probe's retained foreground inference into a sample-time state.
 *
 * UsageEvents timestamps identify transitions, not lease expirations. A resumed
 * app may remain foreground for hours without another ACTIVITY_RESUMED event.
 * Therefore a known retained package is confirmed at each monitoring sample.
 * This also makes daily cycle changes follow the current sample rather than an
 * old resume timestamp. Unknown states and permission recovery never reuse a
 * previously inferred package.
 */
internal object ForegroundStatePolicy {
    fun resolve(
        packageName: String?,
        eventType: String,
        eventTimeMillis: Long,
        nowMillis: Long,
        permissionWasLost: Boolean
    ): ForegroundState {
        if (permissionWasLost || eventTimeMillis <= 0L) {
            return ForegroundState(null, "NO_FOREGROUND_EVENT", nowMillis)
        }
        // A missing package can still carry a meaningful terminal event such as
        // SCREEN_NON_INTERACTIVE, KEYGUARD_SHOWN, or ACTIVITY_PAUSED. Preserve it
        // so the timer records the correct interruption reason.
        return ForegroundState(packageName?.takeUnless { it.isBlank() }, eventType, nowMillis)
    }
}
