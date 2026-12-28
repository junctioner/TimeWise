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
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 150),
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

    @Test
    fun concurrentResumesWithoutPauseReportUnknown() {
        val events = listOf(
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100),
            ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 200)
        )
        val result = ForegroundEventReducer.reduce(ForegroundState(), events)

        assertEquals(null, result.packageName)
        assertEquals(ForegroundEventReducer.AMBIGUOUS_MULTI_WINDOW, result.eventType)
        assertEquals(200L, result.eventTimeMillis)
    }

    @Test
    fun alternatingConcurrentResumesStayUnknownAndAreIdempotent() {
        val events = listOf(
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100),
            ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 200),
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 300),
            ProbeEvent("app.b", ProbeEventKind.ACTIVITY_PAUSED, 350),
            ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 400)
        )
        val once = ForegroundEventReducer.reduce(ForegroundState(), events)
        val twice = ForegroundEventReducer.reduce(once, events)

        assertEquals(null, once.packageName)
        assertEquals(ForegroundEventReducer.AMBIGUOUS_MULTI_WINDOW, once.eventType)
        assertEquals(once, twice)
    }

    @Test
    fun concurrentResumeWithOtherAppPauseStillReportsUnknown() {
        val result = ForegroundEventReducer.reduce(
            ForegroundState(),
            listOf(
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 200),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_PAUSED, 250),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 300)
            )
        )

        assertEquals(null, result.packageName)
        assertEquals(ForegroundEventReducer.AMBIGUOUS_MULTI_WINDOW, result.eventType)
    }

    @Test
    fun ambiguousStatePersistsUntilScreenBoundaryThenSingleResumeRestores() {
        val ambiguous = ForegroundEventReducer.reduce(
            ForegroundState(),
            listOf(
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 200)
            )
        )
        val restored = ForegroundEventReducer.reduce(
            ambiguous,
            listOf(
                ProbeEvent(null, ProbeEventKind.SCREEN_NON_INTERACTIVE, 300),
                ProbeEvent(null, ProbeEventKind.SCREEN_INTERACTIVE, 400),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 500)
            )
        )

        assertEquals("app.b", restored.packageName)
        assertEquals("ACTIVITY_RESUMED", restored.eventType)
        assertEquals(500L, restored.eventTimeMillis)
    }

    @Test
    fun resumesFarApartWithoutPauseDoNotLookLikeSplitScreen() {
        val result = ForegroundEventReducer.reduce(
            ForegroundState(),
            listOf(
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 10_000)
            )
        )

        assertEquals("app.b", result.packageName)
        assertEquals(10_000L, result.eventTimeMillis)
    }

    @Test
    fun ambiguousStateRecoversAfterPauseAndStableSingleResume() {
        val ambiguous = ForegroundState(null, ForegroundEventReducer.AMBIGUOUS_MULTI_WINDOW, 100)
        val result = ForegroundEventReducer.reduce(
            ambiguous,
            listOf(
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 200),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 6_000)
            )
        )

        assertEquals("app.b", result.packageName)
        assertEquals("ACTIVITY_RESUMED", result.eventType)
        assertEquals(6_000L, result.eventTimeMillis)
    }

    @Test
    fun ambiguousStateIsNotClearedByResumeInsideWindow() {
        val ambiguous = ForegroundState(null, ForegroundEventReducer.AMBIGUOUS_MULTI_WINDOW, 100)
        val result = ForegroundEventReducer.reduce(
            ambiguous,
            listOf(
                ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 200),
                ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 300)
            )
        )

        assertEquals(null, result.packageName)
        assertEquals(ForegroundEventReducer.AMBIGUOUS_MULTI_WINDOW, result.eventType)
    }
}
