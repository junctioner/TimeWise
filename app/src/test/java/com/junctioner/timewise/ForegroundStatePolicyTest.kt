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
    fun preservesRecentTransitionTimestampForMonotonicAlignment() {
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
        assertEquals(eventTime, state.eventTimeMillis)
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
    fun missingPackageOrTimestampProducesUnknownState() {
        val now = 1_000_000L
        val missingPackage = ForegroundStatePolicy.resolve(
            null, "NO_FOREGROUND_EVENT", now, now, false
        )
        val missingTimestamp = ForegroundStatePolicy.resolve(
            "com.example.managed", "ACTIVITY_RESUMED", 0L, now, false
        )

        assertEquals(null, missingPackage.packageName)
        assertEquals(null, missingTimestamp.packageName)
    }
}
