package com.junctioner.timewise

/**
 * Platform-independent UsageEvents state reducer.
 *
 * Events must be replayed in timestamp order. The reducer intentionally ignores
 * a background event for an app that is not currently inferred as foreground;
 * this handles delayed PAUSED events from the previous activity during app switches.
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
    fun reduce(initial: ForegroundState, events: List<ProbeEvent>): ForegroundState {
        return events.sortedBy { it.timestamp }.fold(initial) { state, event ->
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
                ProbeEventKind.KEYGUARD_HIDDEN -> ForegroundState(null, event.kind.name, event.timestamp)

                ProbeEventKind.OTHER -> state
            }
        }
    }
}
