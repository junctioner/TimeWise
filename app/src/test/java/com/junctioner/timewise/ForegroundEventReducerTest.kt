package com.junctioner.timewise

import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundEventReducerTest {
    @Test
    fun appSwitchKeepsNewAppWhenOldAppPauseArrivesLater() {
        val result = ForegroundEventReducer.reduce(
            ForegroundState(),
            listOf(
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 200),
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 250)
            )
        )

        assertEquals("app.b", result.packageName)
        assertEquals("ACTIVITY_RESUMED", result.eventType)
        assertEquals(200L, result.eventTimeMillis)
    }

    @Test
    fun pauseOfCurrentAppClearsForeground() {
        val result = ForegroundEventReducer.reduce(
            ForegroundState("app.a", "ACTIVITY_RESUMED", 100),
            listOf(ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 200))
        )

        assertEquals(null, result.packageName)
        assertEquals("ACTIVITY_PAUSED", result.eventType)
    }

    @Test
    fun duplicateResumeEventsAreIdempotent() {
        val events = listOf(
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100),
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100)
        )
        val once = ForegroundEventReducer.reduce(ForegroundState(), events)
        val twice = ForegroundEventReducer.reduce(once, events)

        assertEquals(once, twice)
    }

    @Test
    fun screenOffClearsForegroundAndUnlockDoesNotInventAnApp() {
        val result = ForegroundEventReducer.reduce(
            ForegroundState("app.a", "ACTIVITY_RESUMED", 100),
            listOf(
                ProbeEvent(null, ProbeEventKind.SCREEN_NON_INTERACTIVE, 200),
                ProbeEvent(null, ProbeEventKind.SCREEN_INTERACTIVE, 300)
            )
        )

        assertEquals(null, result.packageName)
        assertEquals("SCREEN_INTERACTIVE", result.eventType)
        assertEquals(300L, result.eventTimeMillis)
    }

    @Test
    fun laterResumeAfterUnlockRestoresForeground() {
        val result = ForegroundEventReducer.reduce(
            ForegroundState("app.a", "ACTIVITY_RESUMED", 100),
            listOf(
                ProbeEvent(null, ProbeEventKind.SCREEN_NON_INTERACTIVE, 200),
                ProbeEvent(null, ProbeEventKind.SCREEN_INTERACTIVE, 300),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 350)
            )
        )

        assertEquals("app.b", result.packageName)
    }

    @Test
    fun replayingOverlappingOlderEventsDoesNotRegressCurrentState() {
        val current = ForegroundState("app.b", "ACTIVITY_RESUMED", 500)
        val result = ForegroundEventReducer.reduce(
            current,
            listOf(
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 200),
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 300),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 400)
            )
        )

        assertEquals(current, result)
    }

    @Test
    fun replayedEventAtCurrentTimestampCannotChangeState() {
        val current = ForegroundState("app.b", "ACTIVITY_RESUMED", 500)
        val result = ForegroundEventReducer.reduce(
            current,
            listOf(ProbeEvent("app.b", ProbeEventKind.ACTIVITY_PAUSED, 500))
        )

        assertEquals(current, result)
    }

    @Test
    fun eventOlderThanCurrentTransitionCannotClearForeground() {
        val result = ForegroundEventReducer.reduce(
            ForegroundState("app.b", "ACTIVITY_RESUMED", 500),
            listOf(ProbeEvent("app.b", ProbeEventKind.ACTIVITY_PAUSED, 450))
        )

        assertEquals("app.b", result.packageName)
        assertEquals(500L, result.eventTimeMillis)
    }

    @Test
    fun eventsAreAppliedChronologicallyEvenIfInputIsUnordered() {
        val result = ForegroundEventReducer.reduce(
            ForegroundState(),
            listOf(
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 300),
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100),
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 200)
            )
        )

        assertEquals(null, result.packageName)
        assertEquals("ACTIVITY_PAUSED", result.eventType)
        assertEquals(200L, result.eventTimeMillis)
    }

    @Test
    fun ownPackageResumeDoesNotOverwriteThirdPartyForeground() {
        val own = "com.junctioner.timewise"
        val result = ForegroundEventReducer.reduce(
            ForegroundState("app.a", "ACTIVITY_RESUMED", 100),
            listOf(
                ProbeEvent(own, ProbeEventKind.ACTIVITY_RESUMED, 200),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 300)
            ),
            own
        )

        assertEquals("app.b", result.packageName)
        assertEquals(300L, result.eventTimeMillis)
    }

    @Test
    fun ownPackageResumeAloneKeepsPreviousThirdPartyForeground() {
        val own = "com.junctioner.timewise"
        val initial = ForegroundState("app.a", "ACTIVITY_RESUMED", 100)
        val result = ForegroundEventReducer.reduce(
            initial,
            listOf(ProbeEvent(own, ProbeEventKind.ACTIVITY_RESUMED, 200)),
            own
        )

        assertEquals(initial, result)
    }

    @Test
    fun ownPackagePauseDoesNotClearThirdPartyForeground() {
        val own = "com.junctioner.timewise"
        val initial = ForegroundState("app.a", "ACTIVITY_RESUMED", 100)
        val result = ForegroundEventReducer.reduce(
            initial,
            listOf(ProbeEvent(own, ProbeEventKind.ACTIVITY_PAUSED, 200)),
            own
        )

        assertEquals(initial, result)
    }

    @Test
    fun pauseImmediatelyBeforeOwnResumeDoesNotClearForeground() {
        val own = "com.junctioner.timewise"
        val initial = ForegroundState("app.a", "ACTIVITY_RESUMED", 100)
        val events = listOf(
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 200),
            ProbeEvent(own, ProbeEventKind.ACTIVITY_RESUMED, 250)
        )
        val result = ForegroundEventReducer.reduce(initial, events, own, 250L)

        assertEquals(initial, result)
    }

    @Test
    fun pauseLongBeforeOwnResumeStillClearsForeground() {
        val own = "com.junctioner.timewise"
        val result = ForegroundEventReducer.reduce(
            ForegroundState("app.a", "ACTIVITY_RESUMED", 100),
            listOf(
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 200),
                ProbeEvent(own, ProbeEventKind.ACTIVITY_RESUMED, 1500)
            ),
            own,
            1500L
        )

        assertEquals(null, result.packageName)
        assertEquals("ACTIVITY_PAUSED", result.eventType)
    }

    @Test
    fun screenOffAfterOwnResumeStillClearsForeground() {
        val own = "com.junctioner.timewise"
        val result = ForegroundEventReducer.reduce(
            ForegroundState("app.a", "ACTIVITY_RESUMED", 100),
            listOf(
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 200),
                ProbeEvent(own, ProbeEventKind.ACTIVITY_RESUMED, 250),
                ProbeEvent(null, ProbeEventKind.SCREEN_NON_INTERACTIVE, 300)
            ),
            own,
            250L
        )

        assertEquals(null, result.packageName)
        assertEquals("SCREEN_NON_INTERACTIVE", result.eventType)
        assertEquals(300L, result.eventTimeMillis)
    }

    @Test
    fun probeOpenPauseRuleIsIdempotentOnReplay() {
        val own = "com.junctioner.timewise"
        val events = listOf(
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 200),
            ProbeEvent(own, ProbeEventKind.ACTIVITY_RESUMED, 250)
        )
        val once = ForegroundEventReducer.reduce(
            ForegroundState("app.a", "ACTIVITY_RESUMED", 100), events, own, 250L
        )
        val twice = ForegroundEventReducer.reduce(once, events, own, 250L)

        assertEquals(once, twice)
    }
}
