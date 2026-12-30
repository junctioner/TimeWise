package com.junctioner.timewise.data

import com.junctioner.timewise.UsageEventClockPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.ZoneOffset

class DataFormatContractTest {

    @Test
    fun monotonicBasisRoundTrip_activeSession() {
        val basis = MonotonicBasis(startElapsedMs = 123456L, endElapsedMs = null, accumulatedSeconds = 42L)
        val encoded = basis.encode()
        assertEquals("{\"startElapsedMs\":123456,\"endElapsedMs\":null,\"accumulatedSeconds\":42}", encoded)
        assertEquals(basis, MonotonicBasis.decode(encoded))
        assertNull(basis.elapsedSeconds)
    }

    @Test
    fun monotonicBasisRoundTrip_closedSessionFloorsToSeconds() {
        val basis = MonotonicBasis(startElapsedMs = 1000L, endElapsedMs = 6999L, accumulatedSeconds = 5L)
        assertEquals(basis, MonotonicBasis.decode(basis.encode()))
        assertEquals(10L, basis.elapsedSeconds)
    }

    @Test
    fun monotonicBasisRejectsMalformedAndOverflow() {
        assertThrows(IllegalArgumentException::class.java) { MonotonicBasis.decode("{}") }
        assertThrows(IllegalArgumentException::class.java) {
            MonotonicBasis.decode("{\"startElapsedMs\":-1,\"endElapsedMs\":null,\"accumulatedSeconds\":0}")
        }
        assertThrows(IllegalArgumentException::class.java) {
            MonotonicBasis.decode("{\"startElapsedMs\":99999999999999999999,\"endElapsedMs\":null,\"accumulatedSeconds\":0}")
        }
        assertThrows(IllegalArgumentException::class.java) { MonotonicBasis(100L, endElapsedMs = 99L) }
    }

    @Test
    fun usageEventClockPolicyResetsCursorOnlyWhenWallClockMovesBackwards() {
        assertEquals(true, UsageEventClockPolicy.shouldResetCursor(2_000L, 1_000L))
        assertEquals(false, UsageEventClockPolicy.shouldResetCursor(1_000L, 2_000L))
        assertEquals(false, UsageEventClockPolicy.shouldResetCursor(1_000L, 1_000L))
        assertEquals(false, UsageEventClockPolicy.shouldResetCursor(0L, 1_000L))
    }

    @Test
    fun invalidRecoveredSessionDoesNotCountProcessDowntime() {
        val previousStart = 10_000L
        val invalidBasis = MonotonicBasis(
            startElapsedMs = previousStart,
            endElapsedMs = previousStart,
            accumulatedSeconds = 37L
        )
        assertEquals(37L, invalidBasis.elapsedSeconds)
    }

    @Test
    fun cycleKeys_defaultMidnightBoundary() {
        val utc = ZoneOffset.UTC
        // 2026-12-28 00:00:00 UTC
        val dayStart = 1798416000000L
        val boundary = CycleKeys.boundaryOf(dayStart + 3_600_000L, zoneId = utc)
        assertEquals("2026-12-28", boundary.cycleId)
        assertEquals(dayStart, boundary.cycleStartMs)
        assertEquals(dayStart + 86_400_000L, boundary.cycleEndMs)
    }

    @Test
    fun cycleKeys_beforeMidnightBelongsToPreviousCycle() {
        val utc = ZoneOffset.UTC
        val dayStart = 1798416000000L
        val boundary = CycleKeys.boundaryOf(dayStart - 1L, zoneId = utc)
        assertEquals("2026-12-27", boundary.cycleId)
        assertEquals(dayStart - 86_400_000L, boundary.cycleStartMs)
        assertEquals(dayStart, boundary.cycleEndMs)
    }

    @Test
    fun cycleKeys_customResetTimeAndNextLocalDate() {
        val utc = ZoneOffset.UTC
        // 2026-12-28 02:30 UTC -> 属于 2026-12-27 03:00 开始的周期
        val boundary = CycleKeys.boundaryOf(1798425000000L, resetHour = 3, resetMinute = 0, zoneId = utc)
        assertEquals("2026-12-27", boundary.cycleId)
        assertEquals("2026-12-28", CycleKeys.nextLocalDate("2026-12-27"))
        assertEquals("2026-12-28", CycleKeys.localDateOf(boundary.cycleEndMs, utc))
        assertThrows(IllegalArgumentException::class.java) { CycleKeys.requireValidResetTime(24, 0) }
        assertThrows(IllegalArgumentException::class.java) { CycleKeys.requireValidResetTime(0, 60) }
    }

    @Test
    fun settingsFormatDefaultsAreValid() {
        CycleKeys.requireValidResetTime(
            TimeWiseSettingsFormat.DEFAULT_DAILY_RESET_HOUR,
            TimeWiseSettingsFormat.DEFAULT_DAILY_RESET_MINUTE
        )
        assertEquals("timewise_preferences", TimeWiseSettingsFormat.DATA_STORE_NAME)
    }

    @Test
    fun convertersRoundTrip() {
        val c = TimeWiseConverters()
        assertEquals("VALID", c.endStatusToString(SessionEndStatus.VALID))
        assertEquals(SessionEndStatus.VALID, c.stringToEndStatus("VALID"))
        assertEquals(SessionEndReason.APP_SWITCH, c.stringToEndReason("APP_SWITCH"))
        assertEquals(ManagementStatus.REMOVED, c.stringToManagementStatus("REMOVED"))
        assertEquals(AuthorizationStatus.CYCLE_EXPIRED, c.stringToAuthorizationStatus("CYCLE_EXPIRED"))
        assertEquals(OverLimitStatus.EXTENDED, c.stringToOverLimitStatus("EXTENDED"))
        assertNull(c.stringToEndReason(null))
    }
}
