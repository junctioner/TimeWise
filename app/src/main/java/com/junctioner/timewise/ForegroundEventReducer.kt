package com.junctioner.timewise

/**
 * Platform-independent UsageEvents state reducer.
 *
 * Events are replayed in timestamp order. Because UsageEvents queries overlap,
 * events older than the last applied state transition must be ignored: replaying
 * an old window must never move the inferred foreground state backwards.
 * Background events for a different app are also ignored, which handles delayed
 * PAUSED events from the previous activity during app switches.
 * Events emitted by the probe application itself are excluded so opening the
 * diagnostic screen never overwrites the inferred third-party foreground app.
 * A third-party pause immediately preceding the probe's own resume is likewise
 * ignored, because it is caused by opening the diagnostic screen.
 */
enum class ProbeEventKind {
    ACTIVITY_RESUMED,
    ACTIVITY_PAUSED,
    MOVE_TO_FOREGROUND,
    MOVE_TO_BACKGROUND,
    SCREEN_INTERACTIVE,
    SCREEN_NON_INTERACTIVE,
    KEYGUARD_SHOWN,
    KEYGUARD_HIDDEN,
    OTHER
}

data class ProbeEvent(
    val packageName: String?,
    val kind: ProbeEventKind,
    val timestamp: Long
)

data class ForegroundState(
    val packageName: String? = null,
    val eventType: String = "NO_FOREGROUND_EVENT",
    val eventTimeMillis: Long = 0L
)

object ForegroundEventReducer {
    /** Maximum gap between a third-party pause and the probe's own resume that is treated as probe-open induced. */
    const val SELF_RESUME_PAUSE_TOLERANCE_MILLIS = 1000L

    fun reduce(
        initial: ForegroundState,
        events: List<ProbeEvent>,
        ownPackageName: String? = null,
        selfResumeTimeMillis: Long? = null
    ): ForegroundState {
        // Exclude the already-consumed boundary as well as older events. This
        // makes replay idempotent even when two system events share a timestamp.
        // Filtering happens before folding so distinct same-millisecond events
        // inside this batch still retain their original chronological order.
        val newEvents = events
            .filter { it.timestamp > initial.eventTimeMillis }
            .filter { ownPackageName == null || it.packageName != ownPackageName }
            .sortedBy { it.timestamp }

        return newEvents.fold(initial) { state, event ->
            when (event.kind) {
                    ProbeEventKind.ACTIVITY_RESUMED,
                    ProbeEventKind.MOVE_TO_FOREGROUND -> {
                        val packageName = event.packageName
                        if (packageName.isNullOrBlank()) state
                        else ForegroundState(packageName, event.kind.name, event.timestamp)
                    }

                    ProbeEventKind.ACTIVITY_PAUSED,
                    ProbeEventKind.MOVE_TO_BACKGROUND -> {
                        // Opening the diagnostic screen pauses the previous app
                        // immediately before the probe's own resume. That pause
                        // must not clear the inferred third-party foreground app.
                        val causedByProbeOpen = selfResumeTimeMillis != null &&
                            event.timestamp <= selfResumeTimeMillis &&
                            selfResumeTimeMillis - event.timestamp <= SELF_RESUME_PAUSE_TOLERANCE_MILLIS
                        if (causedByProbeOpen) state
                        else if (event.packageName != null && event.packageName == state.packageName) {
                            ForegroundState(null, event.kind.name, event.timestamp)
                        } else state
                    }

                    ProbeEventKind.SCREEN_NON_INTERACTIVE,
                    ProbeEventKind.SCREEN_INTERACTIVE,
                    ProbeEventKind.KEYGUARD_SHOWN,
                    ProbeEventKind.KEYGUARD_HIDDEN ->
                        ForegroundState(null, event.kind.name, event.timestamp)

                ProbeEventKind.OTHER -> state
            }
        }
    }
}
