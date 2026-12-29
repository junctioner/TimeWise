package com.junctioner.timewise.timer

import com.junctioner.timewise.ForegroundEventReducer
import com.junctioner.timewise.ForegroundState
import com.junctioner.timewise.data.SessionEndReason
import com.junctioner.timewise.data.SessionEndStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

private fun dayStartMillis(isoDate: String): Long =
    LocalDate.parse(isoDate).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

class ForegroundTimerEngineTest {

    private class FixedClock(
        var elapsedMs: Long = 0L,
        var wallMs: Long = dayStartMillis("2026-12-28")
    ) : TimerClock {
        override fun elapsedRealtimeMs(): Long = elapsedMs
        override fun wallClockMs(): Long = wallMs
    }

    private fun state(
        packageName: String?,
        eventType: String = "ACTIVITY_RESUMED",
        timeMillis: Long = dayStartMillis("2026-12-28")
    ) = ForegroundState(packageName, eventType, timeMillis)

    private fun engine(
        clock: FixedClock,
        eligible: Set<String> = setOf("com.example.managed")
    ): ForegroundTimerEngine = ForegroundTimerEngine(
        clock = clock,
        isEligible = { pkg, _ -> pkg in eligible }
    )

    @Test
    fun opensSessionForEligibleAppAndIsIdempotent() {
        val clock = FixedClock()
        val engine = engine(clock)

        val first = engine.process(state("com.example.managed"))
        assertEquals(1, first.size)
        val open = first[0] as TimerDecision.OpenSession
        assertEquals("com.example.managed", open.segment.packageName)
        assertEquals("2026-12-28", open.segment.cycleId)
        assertEquals(0L, open.segment.startElapsedMs)

        clock.elapsedMs = 4_000L
        val again = engine.process(state("com.example.managed", timeMillis = clock.wallMs))
        assertTrue(again.isEmpty())
    }

    @Test
    fun closesValidSessionOnSwitchToUnmanagedAppUsingMonotonicSeconds() {
        val clock = FixedClock()
        val engine = engine(clock)
        engine.process(state("com.example.managed"))

        clock.elapsedMs = 12_999L
        clock.wallMs += 12_999L
        val decisions = engine.process(state("com.other.app", timeMillis = clock.wallMs))

        assertEquals(1, decisions.size)
        val close = (decisions[0] as TimerDecision.CloseSession).close
        assertEquals(12L, close.elapsedSeconds)
        assertEquals(SessionEndReason.APP_SWITCH, close.reason)
        assertEquals(SessionEndStatus.VALID, close.status)
        assertEquals(dayStartMillis("2026-12-28"), close.cycleStartMs)
        assertEquals(dayStartMillis("2026-12-29"), close.cycleEndMs)
    }

    @Test
    fun systemUiAndUnknownPauseTimerWithoutOpeningSession() {
        val clock = FixedClock()
        val engine = engine(clock)
        engine.process(state("com.example.managed"))

        clock.elapsedMs = 5_000L
        val sysUi = engine.process(state("com.android.permissioncontroller", "ACTIVITY_RESUMED"))
        val sysClose = (sysUi[0] as TimerDecision.CloseSession).close
        assertEquals(SessionEndReason.SYSTEM_UI, sysClose.reason)
        assertEquals(SessionEndStatus.VALID, sysClose.status)
        assertEquals(5L, sysClose.elapsedSeconds)

        engine.process(state("com.example.managed"))
        clock.elapsedMs = 8_000L
        val unknown = engine.process(state(null, ForegroundEventReducer.AMBIGUOUS_MULTI_WINDOW))
        val unknownClose = (unknown[0] as TimerDecision.CloseSession).close
        assertEquals(SessionEndReason.UNKNOWN, unknownClose.reason)
        assertEquals(3L, unknownClose.elapsedSeconds)
        assertTrue(unknown.filterIsInstance<TimerDecision.OpenSession>().isEmpty())
    }

    @Test
    fun screenAndLockEventsCloseWithDedicatedReasons() {
        val clock = FixedClock()
        val engine = engine(clock)
        engine.process(state("com.example.managed"))

        clock.elapsedMs = 2_000L
        val off = engine.process(state(null, "SCREEN_NON_INTERACTIVE"))
        assertEquals(SessionEndReason.SCREEN_OFF, (off[0] as TimerDecision.CloseSession).close.reason)

        engine.process(state("com.example.managed"))
        clock.elapsedMs = 3_000L
        val locked = engine.process(state(null, "KEYGUARD_SHOWN"))
        assertEquals(SessionEndReason.LOCKED, (locked[0] as TimerDecision.CloseSession).close.reason)
    }

    @Test
    fun crossesCycleBoundaryAndStartsNewSessionInNewCycle() {
        val startWall = dayStartMillis("2026-12-28") + 23 * 60 * 60_000L + 59 * 60_000L + 50_000L
        val clock = FixedClock(elapsedMs = 0L, wallMs = startWall)
        val engine = engine(clock)
        engine.process(state("com.example.managed", timeMillis = startWall))

        clock.elapsedMs = 11_000L
        val nextDay = dayStartMillis("2026-12-29") + 1_000L
        clock.wallMs = nextDay
        val decisions = engine.process(state("com.example.managed", timeMillis = nextDay))

        assertEquals(3, decisions.size)
        val changed = decisions[0] as TimerDecision.CycleChanged
        assertEquals("2026-12-28", changed.fromCycleId)
        assertEquals("2026-12-29", changed.boundary.cycleId)
        val close = (decisions[1] as TimerDecision.CloseSession).close
        assertEquals(SessionEndReason.CYCLE_BOUNDARY, close.reason)
        assertEquals(SessionEndStatus.VALID, close.status)
        assertEquals("2026-12-28", close.segment.cycleId)
        assertEquals(10L, close.elapsedSeconds)
        val open = decisions[2] as TimerDecision.OpenSession
        assertEquals("2026-12-29", open.segment.cycleId)
        assertEquals(11_000L, open.segment.startElapsedMs)
    }

    @Test
    fun delayedSamplingAfterCycleBoundaryClosesPreviousCycleAtExactBoundary() {
        val startWall = dayStartMillis("2026-12-28") + 23 * 60 * 60_000L + 59 * 60_000L
        val clock = FixedClock(elapsedMs = 0L, wallMs = startWall)
        val engine = engine(clock)
        engine.process(state("com.example.managed", timeMillis = startWall))

        // Sampling resumes five minutes after midnight. The prior session must
        // stop at midnight, not at the two-minute event-lag cutoff.
        val boundary = dayStartMillis("2026-12-29")
        clock.elapsedMs = 6 * 60_000L
        clock.wallMs = boundary + 5 * 60_000L
        val decisions = engine.process(
            state("com.example.managed", timeMillis = clock.wallMs)
        )

        val close = (decisions[1] as TimerDecision.CloseSession).close
        assertEquals(60L, close.elapsedSeconds)
        assertEquals(60_000L, close.endElapsedMs)
        val open = decisions[2] as TimerDecision.OpenSession
        assertEquals(6 * 60_000L, open.segment.startElapsedMs)
        assertEquals("2026-12-29", open.segment.cycleId)
    }

    @Test
    fun wallClockRollbackAcrossCycleClosesAtLastConfirmedSampleWithoutNegativeTime() {
        val day29 = dayStartMillis("2026-12-29")
        val clock = FixedClock(elapsedMs = 0L, wallMs = day29 + 60_000L)
        val engine = engine(clock)
        engine.process(state("com.example.managed", timeMillis = clock.wallMs))

        clock.elapsedMs = 30_000L
        clock.wallMs += 30_000L
        engine.process(state("com.example.managed", timeMillis = clock.wallMs))
        val lastConfirmedWall = clock.wallMs
        val lastConfirmedElapsed = clock.elapsedMs

        // The wall clock is moved back across midnight while elapsedRealtime
        // continues forward. The uncertain two-second interval is not attributed.
        clock.elapsedMs += 2_000L
        clock.wallMs = day29 - 60_000L
        val decisions = engine.process(state("com.example.managed", timeMillis = clock.wallMs))

        val close = decisions.filterIsInstance<TimerDecision.CloseSession>().single().close
        assertEquals(30L, close.elapsedSeconds)
        assertEquals(lastConfirmedElapsed, close.endElapsedMs)
        assertEquals(lastConfirmedWall, close.endWallMs)
        assertEquals("2026-12-29", close.segment.cycleId)

        val open = decisions.filterIsInstance<TimerDecision.OpenSession>().single()
        assertEquals("2026-12-28", open.segment.cycleId)
        assertEquals(clock.wallMs, open.segment.startWallMs)
        assertEquals(clock.elapsedMs, open.segment.startElapsedMs)
    }

    @Test
    fun wallClockForwardJumpAcrossCyclesDoesNotBackfillUnknownInterval() {
        val day28 = dayStartMillis("2026-12-28")
        val clock = FixedClock(elapsedMs = 0L, wallMs = day28 + 23 * 60 * 60_000L + 59 * 60_000L)
        val engine = engine(clock)
        engine.process(state("com.example.managed", timeMillis = clock.wallMs))

        clock.elapsedMs = 30_000L
        clock.wallMs += 30_000L
        engine.process(state("com.example.managed", timeMillis = clock.wallMs))
        val lastConfirmedWall = clock.wallMs
        val lastConfirmedElapsed = clock.elapsedMs

        clock.elapsedMs += 2_000L
        clock.wallMs = day28 + 2 * 86_400_000L + 60_000L
        val decisions = engine.process(state("com.example.managed", timeMillis = clock.wallMs))

        val close = decisions.filterIsInstance<TimerDecision.CloseSession>().single().close
        assertEquals(30L, close.elapsedSeconds)
        assertEquals(lastConfirmedElapsed, close.endElapsedMs)
        assertEquals(lastConfirmedWall, close.endWallMs)
        assertEquals("2026-12-28", close.segment.cycleId)
        assertEquals("2026-12-30", decisions.filterIsInstance<TimerDecision.OpenSession>().single().segment.cycleId)
    }

    @Test
    fun timeZoneChangeClosesAndReopensAtConfirmedElapsedBoundary() {
        val previousZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            val startWall = java.time.Instant.parse("2026-12-28T12:00:00Z").toEpochMilli()
            val clock = FixedClock(elapsedMs = 0L, wallMs = startWall)
            val engine = engine(clock)
            engine.process(state("com.example.managed", timeMillis = clock.wallMs))

            clock.elapsedMs = 30_000L
            clock.wallMs += 30_000L
            engine.process(state("com.example.managed", timeMillis = clock.wallMs))
            val lastConfirmedWall = clock.wallMs
            val lastConfirmedElapsed = clock.elapsedMs

            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            clock.elapsedMs += 2_000L
            clock.wallMs += 2_000L
            val decisions = engine.process(state("com.example.managed", timeMillis = clock.wallMs))

            val close = decisions.filterIsInstance<TimerDecision.CloseSession>().single().close
            assertEquals(30L, close.elapsedSeconds)
            assertEquals(lastConfirmedElapsed, close.endElapsedMs)
            assertEquals(lastConfirmedWall, close.endWallMs)
            val open = decisions.filterIsInstance<TimerDecision.OpenSession>().single()
            assertEquals(clock.elapsedMs, open.segment.startElapsedMs)
            assertEquals(clock.wallMs, open.segment.startWallMs)
        } finally {
            TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun interruptAfterWallClockRollbackNeverPersistsEndBeforeSessionStart() {
        val startWall = dayStartMillis("2026-12-28") + 60_000L
        val clock = FixedClock(elapsedMs = 10_000L, wallMs = startWall)
        val engine = engine(clock)
        engine.process(state("com.example.managed", timeMillis = startWall))

        clock.elapsedMs += 2_000L
        clock.wallMs = dayStartMillis("2026-12-28")
        val close = (engine.interrupt(SessionEndReason.MONITOR_UNAVAILABLE)
            .single() as TimerDecision.CloseSession).close

        assertEquals(startWall, close.endWallMs)
        assertEquals(12_000L, close.endElapsedMs)
        assertEquals(2L, close.elapsedSeconds)
        assertTrue(close.endWallMs >= close.segment.startWallMs)
    }

    @Test
    fun interruptClosesSessionAsInvalid() {
        val clock = FixedClock()
        val engine = engine(clock)
        engine.process(state("com.example.managed"))

        clock.elapsedMs = 60_000L
        val decisions = engine.interrupt(SessionEndReason.MONITOR_UNAVAILABLE)
        assertEquals(1, decisions.size)
        val close = (decisions[0] as TimerDecision.CloseSession).close
        assertEquals(SessionEndStatus.INVALID, close.status)
        assertEquals(SessionEndReason.MONITOR_UNAVAILABLE, close.reason)
        assertEquals(60L, close.elapsedSeconds)
        assertTrue(engine.interrupt(SessionEndReason.PROCESS_RESTART).isEmpty())
    }

    @Test
    fun effectiveFromDateControlsEligibility() {
        val clock = FixedClock(wallMs = dayStartMillis("2026-12-28"))
        val engine = ForegroundTimerEngine(
            clock = clock,
            isEligible = { _, cycleId -> "2026-12-29" <= cycleId }
        )
        assertTrue(engine.process(state("com.example.managed")).isEmpty())

        val nextDay = dayStartMillis("2026-12-29")
        clock.wallMs = nextDay
        val decisions = engine.process(state("com.example.managed", timeMillis = nextDay))
        assertTrue(decisions.any { it is TimerDecision.CycleChanged })
        assertEquals(1, decisions.filterIsInstance<TimerDecision.OpenSession>().size)
    }

    @Test
    fun monotonicClockNeverProducesNegativeOrSubSecondDuration() {
        val clock = FixedClock(elapsedMs = 100L)
        val engine = engine(clock)
        engine.process(state("com.example.managed"))

        clock.elapsedMs = 99L
        val negative = (engine.interrupt(SessionEndReason.PROCESS_RESTART)[0] as TimerDecision.CloseSession).close
        assertEquals(0L, negative.elapsedSeconds)
        assertEquals(100L, negative.endElapsedMs)
    }

    @Test
    fun delayedSamplingDoesNotInflateDuration() {
        val startWall = dayStartMillis("2026-12-28")
        val clock = FixedClock(elapsedMs = 1_000L, wallMs = startWall)
        val engine = engine(clock)
        engine.process(state("com.example.managed", timeMillis = startWall))

        // 事件发生在 5 秒后，但采样延迟到 30 秒后；单调时钟同步前进 30 秒。
        val eventWall = startWall + 5_000L
        clock.wallMs = startWall + 30_000L
        clock.elapsedMs = 31_000L
        val decisions = engine.process(state("com.huawei.android.launcher", timeMillis = eventWall))

        val close = (decisions[0] as TimerDecision.CloseSession).close
        assertEquals(5L, close.elapsedSeconds)
        assertEquals(6_000L, close.endElapsedMs)
    }

    @Test
    fun resetClearsEngineState() {
        val clock = FixedClock()
        val engine = engine(clock)
        engine.process(state("com.example.managed"))
        engine.reset()
        assertEquals(null, engine.cycleId)
        assertEquals(1, engine.process(state("com.example.managed")).size)
    }

    @Test
    fun interruptWithConfirmedSampleTimeDoesNotBackfillMonitoringGap() {
        val startWall = dayStartMillis("2026-12-28") + 10_000L
        val clock = FixedClock(elapsedMs = 10_000L, wallMs = startWall)
        val engine = engine(clock)
        engine.process(state("com.example.managed", timeMillis = startWall))
        clock.elapsedMs += 4_000L
        clock.wallMs += 4_000L
        engine.process(state("com.example.managed", timeMillis = clock.wallMs))
        val lastConfirmedWall = clock.wallMs
        val lastConfirmedElapsed = clock.elapsedMs

        // Simulate a 60s vendor freeze: no samples run until the clock jumps ahead.
        clock.elapsedMs += 60_000L
        clock.wallMs += 60_000L
        val decisions = engine.interrupt(
            reason = SessionEndReason.MONITOR_UNAVAILABLE,
            confirmedWallMs = lastConfirmedWall,
            confirmedElapsedMs = lastConfirmedElapsed
        )
        val close = (decisions.single() as TimerDecision.CloseSession).close
        assertEquals(SessionEndStatus.INVALID, close.status)
        assertEquals(lastConfirmedWall, close.endWallMs)
        assertEquals(lastConfirmedElapsed, close.endElapsedMs)
        assertEquals(4L, close.elapsedSeconds)
        assertEquals(emptyList<TimerDecision>(), engine.interrupt(SessionEndReason.MONITOR_UNAVAILABLE))

        engine.reset()
        val reopened = engine.process(state("com.example.managed", timeMillis = clock.wallMs))
        val open = (reopened.single() as TimerDecision.OpenSession).segment
        assertEquals(clock.elapsedMs, open.startElapsedMs)
        assertEquals(clock.wallMs, open.startWallMs)
    }

    @Test
    fun selfForegroundBoundaryClosesActiveSessionWithoutCountingTimewiseForeground() {
        val clock = FixedClock()
        val engine = engine(clock)
        engine.process(state("com.example.managed"))

        clock.elapsedMs = 10_000L
        clock.wallMs += 10_000L
        val decisions = engine.process(
            state(null, com.junctioner.timewise.ForegroundBoundaryPolicy.SELF_FOREGROUND_EVENT, clock.wallMs)
        )
        val close = (decisions.single() as TimerDecision.CloseSession).close
        assertEquals(10L, close.elapsedSeconds)
        assertEquals(SessionEndReason.APP_SWITCH, close.reason)
        assertEquals(SessionEndStatus.VALID, close.status)

        // TimeWise stays in foreground for 80s; no time is attributed to the previous app.
        clock.elapsedMs += 80_000L
        clock.wallMs += 80_000L
        assertTrue(engine.process(state(null, "NO_FOREGROUND_EVENT", clock.wallMs)).isEmpty())
    }

    @Test
    fun unlockConfirmationStartsFreshSessionAtUnlockSampleWithoutBackfillingLock() {
        val clock = FixedClock()
        val engine = engine(clock)
        engine.process(state("com.example.managed"))

        clock.elapsedMs = 10_000L
        clock.wallMs += 10_000L
        val lockClose = (engine.process(state(null, "SCREEN_NON_INTERACTIVE", clock.wallMs))
            .single() as TimerDecision.CloseSession).close
        assertEquals(10L, lockClose.elapsedSeconds)
        assertEquals(SessionEndReason.SCREEN_OFF, lockClose.reason)

        // 24s locked, then unlock confirmation re-establishes the same app.
        clock.elapsedMs += 24_000L
        clock.wallMs += 24_000L
        val reopened = engine.process(
            state("com.example.managed", com.junctioner.timewise.ForegroundBoundaryPolicy.UNLOCK_CONFIRMED_EVENT, clock.wallMs)
        )
        val open = (reopened.single() as TimerDecision.OpenSession).segment
        assertEquals(clock.elapsedMs, open.startElapsedMs)
        assertEquals(clock.wallMs, open.startWallMs)
    }
}
