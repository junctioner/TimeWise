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
    fun reduce(
        initial: ForegroundState,
        events: List<ProbeEvent>,
        ownPackageName: String? = null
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
                        if (event.packageName != null && event.packageName == state.packageName) {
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
