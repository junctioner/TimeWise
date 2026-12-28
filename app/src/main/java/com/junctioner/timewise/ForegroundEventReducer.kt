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
 * When two different packages resume without the previous one pausing, multiple
 * windows (split-screen / multi-window / PiP) may hold focus at the same time;
 * the state is then reported as UNKNOWN instead of guessing the last package.
 * Ambiguity clears only after a real pause plus a later single resume beyond the
 * ambiguity window (or a screen/keyguard boundary), so leaving split-screen
 * recovers while a persistent multi-window state stays UNKNOWN.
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

    /** Maximum gap within which two different resumes without a pause indicate concurrent windows. */
    const val CONCURRENT_RESUME_WINDOW_MILLIS = 5000L

    /** State transition name used when concurrent resumed apps make the foreground ambiguous. */
    const val AMBIGUOUS_MULTI_WINDOW = "AMBIGUOUS_MULTI_WINDOW"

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

        var state = initial
        var openResume: Pair<String, Long>? =
            initial.packageName?.let { it to initial.eventTimeMillis }
        // A different package resumed while openResume was still active. Only a
        // prompt pause of that previous package resolves it as an ordinary
        // switch with a delayed pause; anything else means multiple windows may
        // be resumed at once, so the foreground must stay UNKNOWN.
        var pendingPreviousResume: Pair<String, Long>? = null
        var ambiguous = initial.eventType == AMBIGUOUS_MULTI_WINDOW
        var ambiguousAt = initial.eventTimeMillis
        var sawPauseAfterAmbiguity = false

        fun confirmAmbiguity(timestamp: Long) {
            pendingPreviousResume = null
            openResume = null
            ambiguous = true
            ambiguousAt = timestamp
            sawPauseAfterAmbiguity = false
            state = ForegroundState(null, AMBIGUOUS_MULTI_WINDOW, timestamp)
        }

        for (event in newEvents) {
            when (event.kind) {
                ProbeEventKind.ACTIVITY_RESUMED,
                ProbeEventKind.MOVE_TO_FOREGROUND -> {
                    val packageName = event.packageName
                    if (packageName.isNullOrBlank()) continue
                    if (ambiguous) {
                        // A single resume alone cannot prove the other window is
                        // gone; require a real pause and a later stable resume.
                        if (sawPauseAfterAmbiguity &&
                            event.timestamp - ambiguousAt > CONCURRENT_RESUME_WINDOW_MILLIS
                        ) {
                            ambiguous = false
                            sawPauseAfterAmbiguity = false
                            openResume = packageName to event.timestamp
                            state = ForegroundState(packageName, event.kind.name, event.timestamp)
                        }
                        continue
                    }
                    if (pendingPreviousResume != null) {
                        // Another resume arrived instead of the previous app's
                        // pause: two windows can be active simultaneously.
                        confirmAmbiguity(event.timestamp)
                        continue
                    }
                    val open = openResume
                    if (open != null && open.first != packageName &&
                        event.timestamp - open.second <= CONCURRENT_RESUME_WINDOW_MILLIS
                    ) {
                        pendingPreviousResume = open
                    } else {
                        openResume = packageName to event.timestamp
                    }
                    state = ForegroundState(packageName, event.kind.name, event.timestamp)
                }

                ProbeEventKind.ACTIVITY_PAUSED,
                ProbeEventKind.MOVE_TO_BACKGROUND -> {
                    // Opening the diagnostic screen pauses the previous app
                    // immediately before the probe's own resume. That pause
                    // must not clear the inferred third-party foreground app.
                    val causedByProbeOpen = selfResumeTimeMillis != null &&
                        event.timestamp <= selfResumeTimeMillis &&
                        selfResumeTimeMillis - event.timestamp <= SELF_RESUME_PAUSE_TOLERANCE_MILLIS
                    if (causedByProbeOpen) continue
                    if (ambiguous) {
                        sawPauseAfterAmbiguity = true
                        continue
                    }
                    val packageName = event.packageName
                    val pending = pendingPreviousResume
                    if (pending != null) {
                        if (packageName == pending.first &&
                            event.timestamp - pending.second <= CONCURRENT_RESUME_WINDOW_MILLIS
                        ) {
                            // Delayed pause of the previous app confirms a
                            // single-window switch; openResume is the newer app.
                            pendingPreviousResume = null
                        } else {
                            confirmAmbiguity(event.timestamp)
                        }
                        continue
                    }
                    if (packageName != null && packageName == state.packageName) {
                        openResume = null
                        state = ForegroundState(null, event.kind.name, event.timestamp)
                    } else if (packageName != null && packageName == openResume?.first) {
                        openResume = null
                    }
                }

                ProbeEventKind.SCREEN_NON_INTERACTIVE,
                ProbeEventKind.SCREEN_INTERACTIVE,
                ProbeEventKind.KEYGUARD_SHOWN,
                ProbeEventKind.KEYGUARD_HIDDEN -> {
                    openResume = null
                    pendingPreviousResume = null
                    ambiguous = false
                    sawPauseAfterAmbiguity = false
                    state = ForegroundState(null, event.kind.name, event.timestamp)
                }

                ProbeEventKind.OTHER -> Unit
            }
        }

        // An unresolved concurrent resume means the previous app never paused:
        // do not guess a single foreground app from the last event timestamp.
        if (pendingPreviousResume != null) {
            confirmAmbiguity(state.eventTimeMillis)
        }
        return state
    }
}
