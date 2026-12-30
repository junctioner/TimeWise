package com.junctioner.timewise

import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundStatePolicyTest {

    @Test
    fun keepsLongLivedForegroundPackageWhenResumeEventIsOlderThanTwoMinutes() {
        val now = 1_000_000L
        val state = ForegroundStatePolicy.resolve(
            packageName = "com.example.managed",
            eventType = "ACTIVITY_RESUMED",
            eventTimeMillis = now - 10 * 60_000L,
            nowMillis = now,
            permissionWasLost = false
        )

        assertEquals("com.example.managed", state.packageName)
        assertEquals("ACTIVITY_RESUMED", state.eventType)
        // Do not expire a retained foreground state or backfill ten minutes.
        assertEquals(now, state.eventTimeMillis)
    }

    @Test
    fun anchorsRecentTransitionToCurrentSampleTime() {
        val now = 1_000_000L
        val eventTime = now - 30_000L
        val state = ForegroundStatePolicy.resolve(
            packageName = "com.example.managed",
            eventType = "ACTIVITY_RESUMED",
            eventTimeMillis = eventTime,
            nowMillis = now,
            permissionWasLost = false
        )

        assertEquals("com.example.managed", state.packageName)
        assertEquals(now, state.eventTimeMillis)
    }

    @Test
    fun clampsFutureTransitionTimestampToCurrentSample() {
        val now = 1_000_000L
        val state = ForegroundStatePolicy.resolve(
            packageName = "com.example.managed",
            eventType = "ACTIVITY_RESUMED",
            eventTimeMillis = now + 5_000L,
            nowMillis = now,
            permissionWasLost = false
        )

        assertEquals(now, state.eventTimeMillis)
    }

    @Test
    fun permissionRecoveryDoesNotReusePreviouslyInferredForegroundState() {
        val now = 1_000_000L
        val state = ForegroundStatePolicy.resolve(
            packageName = "com.example.managed",
            eventType = "ACTIVITY_RESUMED",
            eventTimeMillis = now - 10_000L,
            nowMillis = now,
            permissionWasLost = true
        )

        assertEquals(null, state.packageName)
        assertEquals("NO_FOREGROUND_EVENT", state.eventType)
        assertEquals(now, state.eventTimeMillis)
    }

    @Test
    fun preservesKnownInterruptionReasonWhenForegroundPackageIsAbsent() {
        val now = 1_000_000L
        val screenOff = ForegroundStatePolicy.resolve(
            null, "SCREEN_NON_INTERACTIVE", now - 100L, now, false
        )
        val locked = ForegroundStatePolicy.resolve(
            null, "KEYGUARD_SHOWN", now - 100L, now, false
        )

        assertEquals(null, screenOff.packageName)
        assertEquals("SCREEN_NON_INTERACTIVE", screenOff.eventType)
        assertEquals("KEYGUARD_SHOWN", locked.eventType)
        assertEquals(now, screenOff.eventTimeMillis)
    }

    @Test
    fun missingPackageOrTimestampProducesUnknownState() {
        val now = 1_000_000L
        val missingPackage = ForegroundStatePolicy.resolve(
            null, "NO_FOREGROUND_EVENT", now, now, false
        )
        val missingTimestamp = ForegroundStatePolicy.resolve(
            "com.example.managed", "ACTIVITY_RESUMED", 0L, now, false
        )

        assertEquals(null, missingPackage.packageName)
        assertEquals("NO_FOREGROUND_EVENT", missingPackage.eventType)
        assertEquals(null, missingTimestamp.packageName)
    }

    @Test
    fun staleEventsBeforeGapRecoveryAreIgnoredWhileRecentEventsPass() {
        val ignoreBefore = 1_000_000L
        assertEquals(true, UsageEventClockPolicy.shouldIgnoreStaleEvent(999_999L, ignoreBefore))
        assertEquals(false, UsageEventClockPolicy.shouldIgnoreStaleEvent(1_000_000L, ignoreBefore))
        assertEquals(false, UsageEventClockPolicy.shouldIgnoreStaleEvent(1_000_001L, ignoreBefore))
        assertEquals(false, UsageEventClockPolicy.shouldIgnoreStaleEvent(999_999L, 0L))
    }

    @Test
    fun longLivedForegroundRemainsOneSessionAndCountsOnlyFromFirstConfirmation() {
        val startWall = 1_000_000L
        val clock = object : com.junctioner.timewise.timer.TimerClock {
            var elapsed = 0L
            override fun elapsedRealtimeMs(): Long = elapsed
            override fun wallClockMs(): Long = startWall + elapsed
        }
        val engine = com.junctioner.timewise.timer.ForegroundTimerEngine(
            clock = clock,
            isEligible = { packageName, _ -> packageName == "com.example.managed" }
        )

        val initial = ForegroundStatePolicy.resolve(
            "com.example.managed", "ACTIVITY_RESUMED",
            startWall - 10 * 60_000L, startWall, false
        )
        val opened = engine.process(initial)
        assertEquals(1, opened.size)

        clock.elapsed = 10 * 60_000L
        val retained = ForegroundStatePolicy.resolve(
            "com.example.managed", "ACTIVITY_RESUMED",
            startWall - 10 * 60_000L, clock.wallClockMs(), false
        )
        assertEquals(0, engine.process(retained).size)

        val closed = engine.interrupt(com.junctioner.timewise.data.SessionEndReason.MONITOR_DISABLED)
        val close = (closed.single() as com.junctioner.timewise.timer.TimerDecision.CloseSession).close
        assertEquals(600L, close.elapsedSeconds)
    }

    @Test
    fun retainedForegroundTriggersCycleChangeAtCurrentSampleAfterMidnight() {
        val dayStart = java.time.LocalDate.parse("2026-12-28")
            .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val clock = object : com.junctioner.timewise.timer.TimerClock {
            var elapsed = 0L
            var wall = dayStart + 23 * 60 * 60_000L + 59 * 60_000L
            override fun elapsedRealtimeMs(): Long = elapsed
            override fun wallClockMs(): Long = wall
        }
        val engine = com.junctioner.timewise.timer.ForegroundTimerEngine(
            clock = clock,
            isEligible = { packageName, _ -> packageName == "com.example.managed" }
        )
        val initial = ForegroundStatePolicy.resolve(
            "com.example.managed", "ACTIVITY_RESUMED",
            dayStart, clock.wall, false
        )
        engine.process(initial)

        clock.elapsed += 120_000L
        clock.wall = dayStart + 24 * 60 * 60_000L + 59_000L
        val retained = ForegroundStatePolicy.resolve(
            "com.example.managed", "ACTIVITY_RESUMED",
            dayStart, clock.wall, false
        )
        val decisions = engine.process(retained)

        assertEquals(3, decisions.size)
        assertEquals("2026-12-29", (decisions[0] as com.junctioner.timewise.timer.TimerDecision.CycleChanged).boundary.cycleId)
        assertEquals(
            com.junctioner.timewise.data.SessionEndReason.CYCLE_BOUNDARY,
            (decisions[1] as com.junctioner.timewise.timer.TimerDecision.CloseSession).close.reason
        )
        assertEquals(
            "2026-12-29",
            (decisions[2] as com.junctioner.timewise.timer.TimerDecision.OpenSession).segment.cycleId
        )
    }
}
